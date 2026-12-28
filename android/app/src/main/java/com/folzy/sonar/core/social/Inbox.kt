package com.folzy.sonar.core.social

import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.Track
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject

// Входящие от друзей (docs/PACK_2.md §12–§13, API.md «Реакции и предложения») — порт `ios/Sonar/Core/Account/Inbox.swift`:
// реакции на «сейчас играет» и «Предложить в очередь». Правила [InboxCore] — зеркало ПК `windows/src/lib/inbox-core.ts`,
// **менять в обоих местах: ПК, iPhone, Android** (тесты `InboxCoreTest.kt` / `inbox-core.test.ts` / `InboxCoreTests.swift`).
// Доставка: опрос `GET /inbox?since=` раз в минуту, пока Sonar на экране ([InboxStore.startPolling] — включает экран или
// жизненный цикл приложения; пока опроса нет, сервер считает, что приложение «не слушает», и шлёт реакции в Telegram).
// Живое событие `inbox.item` придёт из сообщений (`core/dm`) через [InboxStore.receive]. Очередь воспроизведения сервер не
// трогает: «Играть следом» / «В очередь» ставит трек получатель сам (`enqueue` в [InboxStore.answer]).

/** Карточка трека в реакции и предложении (и «любимые» профиля друга): `duration_ms` у сервера бывает `null`. */
@Serializable
data class InboxCard(
    val ref: String,
    val title: String,
    val artist: String,
    @SerialName("cover_url") val coverUrl: String? = null,
    @SerialName("duration_ms") val durationMs: Int? = null,
) {
    fun toTrack(): Track = Track(ref = ref, title = title, artist = artist, durationMs = durationMs ?: 0, coverUrl = coverUrl)

    companion object {
        fun of(track: Track): InboxCard = InboxCard(track.ref, track.title, track.artist, track.coverUrl, track.durationMs)
    }
}

@Serializable
data class InboxItem(
    val id: String,
    /** `reaction` · `suggestion`. */
    val kind: String,
    val from: From,
    val track: InboxCard? = null,
    val emoji: String? = null,
    /** `next` · `queue` · `no`; `null` — ещё не ответили. */
    val answer: String? = null,
    @SerialName("created_at") val createdAt: Long,
    @SerialName("updated_at") val updatedAt: Long,
    @SerialName("read_at") val readAt: Long? = null,
) {
    @Serializable
    data class From(val username: String, @SerialName("display_name") val displayName: String = "")

    val name: String get() = from.displayName.ifEmpty { from.username }
    internal val target: InboxTarget get() = InboxTarget(id, from.username, track?.ref, createdAt)
}

/** Прочтение меняет updatedAt, но событие и его трек остаются теми же. */
internal data class InboxTarget(val id: String, val sender: String, val ref: String?, val createdAt: Long)

enum class InboxAnswer(val raw: String) { Next("next"), Queue("queue"), No("no") }

/** Ответ на предложение: элемент и `repeat` — на этот вопрос уже так ответили (другое устройство, повтор запроса). */
data class InboxAnswered(val item: InboxItem, val repeated: Boolean)

object InboxCore {
    /** Те же шесть, что `inbox.EMOJI` на сервере. */
    val reactions: List<String> = listOf("🔥", "❤️", "😂", "😮", "😢", "👀")
    const val KEEP_MS: Long = 7 * 86_400_000L

    /** Не чаще раза в 30 с от одного к одному — сервер ответит 429, кнопки гасим заранее. */
    const val REACT_GAP_MS: Long = 30_000L

    /** Слить свежие элементы со старыми: по id побеждает больший `updatedAt`; новые сверху. */
    fun merge(old: List<InboxItem>, fresh: List<InboxItem>): List<InboxItem> {
        val byId = LinkedHashMap<String, InboxItem>()
        old.forEach { byId[it.id] = it }
        for (item in fresh) {
            val was = byId[item.id]
            if (was != null && item.updatedAt < was.updatedAt) continue
            byId[item.id] = item
        }
        // при равных `createdAt` — по id как строка (UTF-16, как `<` в JS на ПК)
        return byId.values.sortedWith(compareByDescending<InboxItem> { it.createdAt }.thenBy { it.id })
    }

    /** Курсор для `GET /inbox?since=`. */
    fun cursor(items: List<InboxItem>): Long = items.fold(0L) { m, i -> maxOf(m, i.updatedAt) }

    fun recent(items: List<InboxItem>, now: Long): List<InboxItem> = items.filter { now - it.createdAt < KEEP_MS && it.track != null }

    /** Предложения, на которые ещё не ответили, — старые первыми (карточки по одной). */
    fun pending(items: List<InboxItem>, now: Long): List<InboxItem> =
        recent(items, now).filter { it.kind == "suggestion" && it.answer == null }.sortedBy { it.createdAt }

    /** Реакции из свежей пачки, которых ещё не было, — для тоста после опроса (как ПК `newReactions`). */
    fun newReactions(old: List<InboxItem>, fresh: List<InboxItem>): List<InboxItem> {
        val known = old.mapTo(HashSet()) { it.id }
        return fresh.filter { it.kind == "reaction" && it.readAt == null && it.id !in known }
    }

    fun canReact(lastSent: Long?, now: Long): Boolean = lastSent == null || now - lastSent >= REACT_GAP_MS

    /** Тост о реакции: «Костя 🔥 «Трек»» — как ПК `reactionText`. */
    fun reactionText(item: InboxItem): String = "${item.name} ${item.emoji.orEmpty()} «${item.track?.title.orEmpty()}»"
}

/** Запросы входящих: настоящий — [ApiInbox], в тестах — свой. Ошибки — [ApiError]. */
interface InboxApi {
    suspend fun list(since: Long, sinceId: String? = null): List<InboxItem>

    suspend fun react(to: String, track: Track, emoji: String)

    suspend fun suggest(to: String, track: Track)

    suspend fun markRead(id: String): InboxItem

    suspend fun answer(id: String, action: InboxAnswer): InboxAnswered
}

class ApiInbox(private val client: ApiClient) : InboxApi {
    @Serializable
    private class ListBody(val items: List<InboxItem> = emptyList())

    override suspend fun list(since: Long, sinceId: String?): List<InboxItem> {
        val query = buildList {
            add("since" to since.toString())
            if (sinceId != null) add("since_id" to sinceId)
        }
        return client.send("GET", "inbox", ListBody.serializer(), query = query).items
    }

    override suspend fun react(to: String, track: Track, emoji: String) {
        val body = ApiClient.obj(
            "to" to JsonPrimitive(to),
            "ref" to JsonPrimitive(track.ref),
            "emoji" to JsonPrimitive(emoji),
            "track" to ApiClient.encode(InboxCard.serializer(), InboxCard.of(track)),
        )
        client.call("POST", "reactions", body)
    }

    override suspend fun suggest(to: String, track: Track) {
        // карточка с `kind: "track"` — как ПК `{...card, kind: 'track'}`
        val card = ApiClient.encode(InboxCard.serializer(), InboxCard.of(track)).jsonObject
        val body = ApiClient.obj("to" to JsonPrimitive(to), "track" to JsonObject(card + ("kind" to JsonPrimitive("track"))))
        client.call("POST", "suggestions", body)
    }

    override suspend fun markRead(id: String): InboxItem =
        client.send("POST", "inbox/$id/read", InboxItem.serializer(), body = ApiClient.obj())

    override suspend fun answer(id: String, action: InboxAnswer): InboxAnswered {
        // id — из сервера (`i_` + base64url), `ApiClient` кодирует путь сам
        val json: JsonElement = client.send(
            "POST",
            "suggestions/$id/answer",
            JsonElement.serializer(),
            body = ApiClient.obj("action" to JsonPrimitive(action.raw)),
        )
        val item = try {
            SonarJson.decodeFromJsonElement(InboxItem.serializer(), json)
        } catch (_: IllegalArgumentException) {
            throw ApiError.badResponse
        }
        val repeated = (json.jsonObject["repeat"] as? JsonPrimitive)?.booleanOrNull ?: false
        return InboxAnswered(item, repeated)
    }
}

/**
 * Входящие от друзей (iPhone `InboxStore`). Без входа или в офлайне — тихо пусто; действия бросают [ApiError].
 * Состояние привязано к аккаунту: другой пользователь — чистый лист ([myUsername], [reset] при выходе).
 */
class InboxStore(
    private val api: InboxApi,
    private val isOffline: () -> Boolean,
    private val hasSession: () -> Boolean,
    /** Область входящих учитывает сервер, владельца и текущий вход. */
    private val myUsername: () -> String,
    private val resolveTrack: suspend (String) -> Track?,
    /** `notify.reactions` (по умолчанию включено): показывать ли тост о реакции. */
    private val notifyReactions: () -> Boolean = { true },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val itemsFlow = MutableStateFlow<List<InboxItem>>(emptyList())
    private val sentFlow = MutableStateFlow<Map<String, Long>>(emptyMap())
    private val toastFlow = MutableStateFlow<InboxItem?>(null)
    private val missingFlow = MutableStateFlow<Set<InboxTarget>>(emptySet())
    private val answeringFlow = MutableStateFlow<Set<String>>(emptySet())
    private val loading = AtomicBoolean(false)
    private var owner = ""
    private var revision = 0L
    private var reloadAfterPage = false
    private var waitingForList = emptySet<String>()

    /** Первая загрузка прошла: дальше новые реакции из опроса — тостом (до неё — старьё за неделю, без тостов). */
    private var primed = false
    private var poller: Job? = null

    /** Всё за неделю, новые сверху. */
    val items: StateFlow<List<InboxItem>> = itemsFlow.asStateFlow()

    /** Когда я последний раз реагировал другу (ник → мс). */
    val sent: StateFlow<Map<String, Long>> = sentFlow.asStateFlow()

    /** Свежая реакция для тоста: экран показывает и зовёт [consumeToast]. */
    val toast: StateFlow<InboxItem?> = toastFlow.asStateFlow()

    /** Предложения, на которые ответ уже ушёл: второй тап не ставит трек в очередь ещё раз. */
    val answering: StateFlow<Set<String>> = answeringFlow.asStateFlow()

    /** Недоступность касается одного предложения, не скрывает его из истории и не означает ответ. */
    internal val missing = missingFlow.asStateFlow()

    val available: Boolean get() = !isOffline() && hasSession()

    /** Предложения без ответа — карточки по одной, старые первыми. */
    fun waiting(): List<InboxItem> = if (owner == myUsername()) InboxCore.pending(itemsFlow.value, clock()) else emptyList()

    /** Что предлагали мне за неделю (экран «Друзья»). */
    fun suggested(): List<InboxItem> = events("suggestion")

    fun events(kind: String): List<InboxItem> {
        if (owner != myUsername()) return emptyList()
        val now = clock()
        return itemsFlow.value.filter { it.kind == kind && now - it.createdAt < InboxCore.KEEP_MS }
    }

    suspend fun markRead(item: InboxItem) {
        if (item.readAt != null || !belongsToOwner(item)) return
        requireClient()
        val who = myUsername()
        val source = synchronized(lock) { revision }
        val saved = api.markRead(item.id)
        synchronized(lock) {
            if (revision != source || !belongsToOwner(item) || owner != who || myUsername() != who || saved.id != item.id || !hasSession()) return
            itemsFlow.value = InboxCore.merge(itemsFlow.value, listOf(saved))
        }
    }

    fun canReact(username: String): Boolean = InboxCore.canReact(sentFlow.value[username], clock())

    fun consumeToast() {
        toastFlow.value = null
    }

    /** Выход из аккаунта: входящие, паузы реакций и тост уходят, опрос останавливается. */
    fun reset() {
        stopPolling()
        synchronized(lock) { clearLocked("") }
    }

    private fun resetIfOtherAccount() {
        val me = myUsername()
        synchronized(lock) {
            if (owner != me) clearLocked(me)
        }
    }

    private var pageAfter: InboxItem? = null

    private fun clearLocked(newOwner: String) {
        pageAfter = null
        owner = newOwner
        revision++
        reloadAfterPage = false
        waitingForList = emptySet()
        missingFlow.value = emptySet()
        itemsFlow.value = emptyList()
        sentFlow.value = emptyMap()
        toastFlow.value = null
        primed = false
        answeringFlow.value = emptySet()
    }

    /** До свежего снимка старые события сокета не возвращают карточки и тосты. */
    fun contactChanged(peer: String) = synchronized(lock) {
        revision++
        waitingForList += peer
        val ids = itemsFlow.value.filter { it.from.username == peer }.mapTo(mutableSetOf()) { it.id }
        itemsFlow.value = itemsFlow.value.filterNot { it.id in ids }
        answeringFlow.value -= ids
        missingFlow.value = missingFlow.value.filterNotTo(hashSetOf()) { it.sender == peer }
        sentFlow.value -= peer
        if (toastFlow.value?.from?.username == peer) toastFlow.value = null
        pageAfter = null
        primed = false
        if (loading.get()) reloadAfterPage = true
    }

    /** Забрать новое с сервера (с курсора). Ошибка запроса — тихо, прежнее остаётся. */
    suspend fun load() {
        if (!available || !loading.compareAndSet(false, true)) return
        try {
            resetIfOtherAccount()
            val (startedOwner, source) = synchronized(lock) { owner to revision }
            do {
                val after = synchronized(lock) { pageAfter }
                val fetched = try {
                    api.list(after?.updatedAt ?: 0L, after?.id)
                } catch (_: ApiError) {
                    return
                }
                synchronized(lock) {
                    if (source != revision || owner != startedOwner || myUsername() != startedOwner || !available) return
                    val old = itemsFlow.value
                    val fresh = InboxCore.newReactions(old, fetched)
                    itemsFlow.value = InboxCore.merge(old, fetched)
                    if (primed && fresh.isNotEmpty() && notifyReactions()) toastFlow.value = fresh.last()
                    fetched.lastOrNull()?.let { pageAfter = it }
                    if (fetched.size < 200) {
                        primed = true
                        waitingForList = emptySet()
                    }
                }
            } while (fetched.size == 200)
        } finally {
            val again = synchronized(lock) {
                loading.set(false)
                reloadAfterPage.also { reloadAfterPage = false }
            }
            if (again) load()
        }
    }

    /** Опрос, пока Sonar на экране (iPhone: `SonarApp` включает на `.active`, выключает в фоне). */
    fun startPolling(scope: CoroutineScope) {
        if (poller?.isActive == true) return
        poller = scope.launch {
            while (isActive) {
                load()
                delay(POLL_EVERY_MS)
            }
        }
    }

    fun stopPolling() {
        poller?.cancel()
        poller = null
    }

    /** Живое событие `inbox.item` (из сообщений). */
    fun receive(item: InboxItem) {
        resetIfOtherAccount()
        synchronized(lock) {
            if (item.from.username in waitingForList) return
            val known = itemsFlow.value.any { it.id == item.id }
            itemsFlow.value = InboxCore.merge(itemsFlow.value, listOf(item))
            if (!known && item.kind == "reaction" && item.readAt == null && notifyReactions()) toastFlow.value = item
        }
    }

    /** Реакция другу на трек, который у него играет. Чаще раза в 30 с — молча ничего (кнопки погашены). */
    suspend fun react(username: String, track: Track, emoji: String) {
        if (!canReact(username)) return
        requireClient()
        val at = clock()
        sentFlow.update { it + (username to at) }
        api.react(username, track, emoji)
    }

    suspend fun suggest(username: String, track: Track) {
        requireClient()
        api.suggest(username, track)
    }

    private fun belongsToOwner(item: InboxItem): Boolean = synchronized(lock) {
        owner == myUsername() && itemsFlow.value.any {
            it.id == item.id && it.kind == item.kind && it.from.username == item.from.username &&
                it.track?.ref == item.track?.ref && it.answer == item.answer
        }
    }

    /** Один запрос для кнопок и открытия карточки. Отложенный ответ не должен открыть трек исчезнувшего события. */
    internal suspend fun resolveCurrent(item: InboxItem): Track? {
        val who = myUsername()
        val source = synchronized(lock) {
            if (!belongsToOwner(item)) return null
            revision
        }
        requireClient()
        val ref = item.track?.ref
        val found = try {
            ref?.let { resolveTrack(it) }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
        val track = found?.takeIf { it.ref == ref && it.available }
        synchronized(lock) {
            if (who != myUsername() || source != revision || !belongsToOwner(item)) return null
            requireClient()
            if (item.kind == "suggestion" && item.answer == null) {
                if (track == null) {
                    val pending = waiting().mapTo(hashSetOf()) { it.target }
                    missingFlow.value = missingFlow.value.intersect(pending) + item.target
                } else missingFlow.value -= item.target
            }
        }
        return track ?: throw ApiError(404, "missing_track", "Объект больше недоступен")
    }

    /**
     * Для постановки проверяем запись у самого сервиса. Исходная карточка — только подпись события.
     * Сначала ответ серверу (карточка гаснет на всех моих устройствах), потом — [enqueue] (`next` — «Играть следом», иначе
     * в конец). Уже отвечено (здесь, с другого устройства, `409 answered`) — в очередь не ставим, список подтягиваем заново.
     */
    suspend fun answer(item: InboxItem, action: InboxAnswer, enqueue: (Track, Boolean) -> Unit) {
        if (item.track == null || item.kind != "suggestion" || item.answer != null) return
        requireClient()
        val who = myUsername()
        val source = synchronized(lock) {
            if (!belongsToOwner(item) || item.id in answeringFlow.value) return
            answeringFlow.value += item.id
            revision
        }
        try {
            val resolved = if (action == InboxAnswer.No) null else {
                val found = resolveCurrent(item)
                if (who != myUsername() || synchronized(lock) { source != revision || !belongsToOwner(item) }) return
                found ?: return
            }
            val saved = try {
                api.answer(item.id, action)
            } catch (error: ApiError) {
                if (error.code != ANSWERED_CODE) throw error
                load()
                return
            }
            synchronized(lock) {
                if (source != revision || !belongsToOwner(item) || who != owner || who != myUsername() || !hasSession() || saved.item.id != item.id) return
                itemsFlow.value = InboxCore.merge(itemsFlow.value, listOf(saved.item))
            }
            if (resolved != null && !saved.repeated && saved.item.answer == action.raw &&
                saved.item.track?.ref == resolved.ref && who == myUsername() && available && synchronized(lock) { revision == source }
            ) enqueue(resolved, action == InboxAnswer.Next)
        } finally {
            synchronized(lock) {
                if (owner == who) answeringFlow.value -= item.id
            }
        }
    }

    private fun requireClient() {
        if (isOffline()) throw SocialErrors.offline()
        if (!hasSession()) throw SocialErrors.signedOut()
    }

    companion object {
        const val POLL_EVERY_MS = 60_000L

        /** Ключ настройки «показывать тост о реакции» (ПК и iPhone, синк). */
        const val NOTIFY_KEY = "notify.reactions"

        private const val ANSWERED_CODE = "answered"
    }
}
