package com.folzy.sonar.core.account

import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive

// Места в Sonar Deep — порт `ios/Sonar/Core/Account/DeepSeats.swift` (ПК — `pages/settings/DeepStatus.svelte` + `deep-seats.ts`):
// место отдают только другу, список «Пригласить в подписку» — друзья без Deep (сервер кладёт его в `seats.candidates`).
// Запросы — общий `ApiClient` с сессией аккаунта (docs/API.md «Оплата и Sonar Deep»). **Правила менять в обоих местах: ПК,
// iPhone, Android.** Не перенесено: список друзей (`FriendsStore`) — друзей на Android ещё нет (A9), поэтому пустой список
// кандидатов всегда подписан «Здесь появятся друзья без Sonar Deep».

/** Человек в подписке: владелец, занятое место или кандидат на место. */
@Serializable
data class DeepSeatMember(
    val username: String,
    @SerialName("display_name") val displayName: String = "",
    @SerialName("avatar_url") val avatarUrl: String? = null,
    /** Только у занятых мест: `false` — тариф сейчас даёт меньше мест, это место не действует. */
    val active: Boolean? = null,
)

/** Места подписки — только у владельца своей подписки. */
@Serializable
data class DeepSeats(
    val total: Int,
    val members: List<DeepSeatMember> = emptyList(),
    /** Нет поля (старый сервер) — пусто. */
    val candidates: List<DeepSeatMember>? = null,
) {
    val free: Int get() = total - members.size
}

/** Ответ `GET /me/subscription` и действий с местами (`POST` / `DELETE /me/subscription/seats…`). */
@Serializable
data class DeepSubscriptionState(
    val deep: Boolean,
    val plan: String? = null,
    /** Конец срока, мс Unix. */
    @SerialName("ends_at") val endsAt: Long? = null,
    /** `own` — своя подписка, `seat` — место в чужой. */
    val via: String? = null,
    val owner: DeepSeatMember? = null,
    val seats: DeepSeats? = null,
    // Informational schedule from live API, optional on older servers.
    @SerialName("plan_ends_at") val planEndsAt: Long? = null,
    @SerialName("subscription_ends_at") val subscriptionEndsAt: Long? = null,
    @SerialName("next_plan") val nextPlan: String? = null,
    @SerialName("next_plan_starts_at") val nextPlanStartsAt: Long? = null,
) {
    val isSeat: Boolean get() = via == "seat" && owner != null
}

object DeepSeatsCore {
    data class Timeline(val planEndsAt: Long? = null, val totalEndsAt: Long? = null,
                        val nextPlan: String? = null, val nextStartsAt: Long? = null)

    /** Never label a legacy overall expiry as the end of today's tier. */
    fun timeline(state: DeepSubscriptionState): Timeline {
        fun valid(value: Long?) = value?.takeIf { it in 1L..253_402_300_799_999L }
        if (!state.deep) return Timeline()
        val legacy = valid(state.endsAt)
        val total = valid(state.subscriptionEndsAt)?.takeIf { legacy == null || it <= legacy } ?: legacy
        val current = valid(state.planEndsAt)?.takeIf { total == null || it <= total }
        if (state.via == "seat") return Timeline(current, current)
        val next = state.nextPlan?.takeIf { it != state.plan && SonarDeep.plan(it) != null }
        val start = valid(state.nextPlanStartsAt)
        return if (state.via == "own" && current != null && total != null && total > current && next != null && start == current)
            Timeline(current, total, next, start)
        else Timeline(current, total)
    }

    /** Что написать, когда отдавать некому: нет друзей, у всех друзей уже есть Deep или мы не знаем (список друзей не загрузился). */
    enum class Empty { NoFriends, AllDeep, Unknown }

    /** Как ПК `candidatesOf`: кандидаты из ответа сервера; нет поля (старый сервер) — пустой список. */
    fun candidates(seats: DeepSeats?): List<DeepSeatMember> = seats?.candidates.orEmpty()

    /** Как ПК `seatsEmpty`: `friendsCount` — сколько друзей у пользователя в клиенте, `null`, пока список не загрузился. */
    fun emptyNote(friendsCount: Int?): Empty = when {
        friendsCount == null -> Empty.Unknown
        friendsCount == 0 -> Empty.NoFriends
        else -> Empty.AllDeep
    }

    /** Ник для запроса: без пробелов и «@», в нижнем регистре (iPhone `FriendsCore.cleanNick`). */
    fun cleanNick(raw: String): String = raw.trim().removePrefix("@").lowercase(Locale.ROOT)

    private val nickChars = Regex("[a-z0-9_.]+")

    /** Ник можно класть в путь запроса: логины сервера — только `a-z 0-9 _ .` (чужое из ссылки в запросы не пускаем). */
    fun validNick(raw: String): Boolean = nickChars.matches(cleanNick(raw))
}

/** Запросы подписки и мест: настоящий — [ApiDeepSeats], в тестах — свой. */
interface DeepSeatsApi {
    suspend fun state(): DeepSubscriptionState

    suspend fun give(username: String): DeepSubscriptionState

    /** Забрать место; свой ник — уйти с чужого. */
    suspend fun take(username: String): DeepSubscriptionState
}

class ApiDeepSeats(private val client: ApiClient, private val expectedSession: (() -> String?)? = null) : DeepSeatsApi {
    private suspend fun request(method: String, path: String, body: kotlinx.serialization.json.JsonElement? = null): DeepSubscriptionState {
        val expected = expectedSession ?: return client.send(method, path, DeepSubscriptionState.serializer(), body = body)
        val session = expected() ?: throw ApiError(0, "signed_out", DeepSeatsStore.SIGNED_OUT)
        return client.sendForSession(method, path, DeepSubscriptionState.serializer(), session, body = body)
    }

    override suspend fun state(): DeepSubscriptionState = request("GET", "me/subscription")

    override suspend fun give(username: String): DeepSubscriptionState = request(
        "POST",
        "me/subscription/seats",
        body = ApiClient.obj("username" to JsonPrimitive(DeepSeatsCore.cleanNick(username))),
    )

    override suspend fun take(username: String): DeepSubscriptionState {
        if (!DeepSeatsCore.validNick(username)) throw ApiError(400, "invalid", AccountValidation.LOGIN_CHARS_PROBLEM)
        return request("DELETE", "me/subscription/seats/${DeepSeatsCore.cleanNick(username)}")
    }
}

/**
 * Состояние мест и запросы (iPhone `DeepSeatsStore`). Без входа или в офлайне — тихо пусто; действия бросают [ApiError] с
 * ключом перевода в `message` (на экран — `text()`).
 */
class DeepSeatsStore(
    private val api: DeepSeatsApi,
    private val isOffline: () -> Boolean,
    private val hasSession: () -> Boolean,
    private val myUsername: () -> String?,
    /** `/me` перечитываем после действия — замки Deep пересчитаются. */
    private val refreshMe: suspend () -> Unit,
    private val isCurrentOwner: () -> Boolean = { true },
) {
    private val infoFlow = MutableStateFlow<DeepSubscriptionState?>(null)
    private val busyFlow = MutableStateFlow(false)

    val info: StateFlow<DeepSubscriptionState?> = infoFlow.asStateFlow()
    val busy: StateFlow<Boolean> = busyFlow.asStateFlow()

    /** Подписка с сервера. Сервер молчит — карточку не показываем, тарифы на экране работают и так (как ПК). */
    suspend fun load() {
        if (isOffline() || !hasSession() || !isCurrentOwner()) {
            infoFlow.value = null
            return
        }
        val data = try {
            api.state()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: ApiError) {
            null
        }
        currentCoroutineContext().ensureActive()
        if (isCurrentOwner() && hasSession() && !isOffline()) infoFlow.value = data
        else infoFlow.value = null
    }

    /**
     * Отдать место другу. `403 not_friends` и остальные ошибки — с текстом сервера. Результат: `true` — сделано,
     * `false` — пропущено, потому что другое действие ещё идёт (тост «готово» тогда не нужен).
     */
    suspend fun give(username: String): Boolean = act { api.give(username) }

    /** Владелец забирает место. Результат — как у [give]. */
    suspend fun take(username: String): Boolean = act { api.take(username) }

    /** Уйти с чужого места: тот же запрос со своим ником. Результат — как у [give]. */
    suspend fun leave(): Boolean {
        val me = myUsername()
        if (me.isNullOrEmpty()) throw ApiError(0, "signed_out", SIGNED_OUT)
        return take(me)
    }

    /** Действие: сервер отвечает новым состоянием; пока идёт одно — второе не запускаем (`false`). */
    private suspend fun act(run: suspend () -> DeepSubscriptionState): Boolean {
        if (!busyFlow.compareAndSet(expect = false, update = true)) return false
        try {
            if (isOffline()) throw ApiError(0, "offline", OFFLINE)
            if (!hasSession() || !isCurrentOwner()) throw ApiError(0, "signed_out", SIGNED_OUT)
            val data = run()
            currentCoroutineContext().ensureActive()
            if (!isCurrentOwner() || !hasSession() || isOffline()) { infoFlow.value = null; return false }
            infoFlow.value = data
            try {
                refreshMe()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: ApiError) {
                // состояние мест уже новое; `/me` дочитается при следующем запуске
            }
            return isCurrentOwner() && hasSession() && !isOffline()
        } finally {
            busyFlow.value = false
        }
    }

    companion object {
        const val OFFLINE = "Нет доступа к сети: включён офлайн-режим"
        const val SIGNED_OUT = "Войди в аккаунт Sonar"
    }
}
