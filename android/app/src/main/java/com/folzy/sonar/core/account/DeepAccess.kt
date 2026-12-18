package com.folzy.sonar.core.account

import com.folzy.sonar.core.i18n.t
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

// Эффективные права и их основание — порт ПК `windows/src/lib/access.ts` и iPhone `SonarDeepAccess.swift`
// (правила менять во всех трёх местах). Режим «Тестировать как бесплатный пользователь» включает только
// подтверждённый сервером Dev; в нём — бесплатный Sonar с включёнными пределами и замками, даже при выключенных
// платежах. Сервер свои права проверяет сам (сборки, чаты, комнаты, админка) — режим их не трогает.
object DeepAccess {
    /** Почему функции открыты или закрыты — для экрана подписки, отдельно от оплаты. */
    enum class Basis { Paid, Seat, Dev, TestFree, PaymentsOff, Guest, Free }

    /** Пределы бесплатного (ПК `FREE_LIMITS`): своих плейлистов и треков за один перенос. */
    const val FREE_PLAYLISTS = 5
    const val FREE_IMPORT_TRACKS = 2000

    /** Функции Deep закрыты: сервер включил пределы, а Deep нет (ПК `deepLocked`). */
    fun locked(sub: SonarDeep.Subscription): Boolean = sub.enforced && !sub.deep

    /** Включить тест Free можно только вошедшему Dev из проверенного `/me` (не по нику). */
    fun canTestFree(real: SonarDeep.Subscription, signedIn: Boolean): Boolean = signedIn && real.tier == SonarDeep.Tier.Dev

    fun testFreeActive(real: SonarDeep.Subscription, signedIn: Boolean, on: Boolean): Boolean = on && canTestFree(real, signedIn)

    /** Права, по которым работает приложение: в тесте Free — бесплатный Sonar с пределами, иначе настоящие. */
    fun effective(real: SonarDeep.Subscription, signedIn: Boolean, testFree: Boolean): SonarDeep.Subscription =
        if (testFreeActive(real, signedIn, testFree)) {
            SonarDeep.Subscription(SonarDeep.Tier.Free, deep = false, unlimited = false, enforced = true)
        } else {
            real
        }

    /** Основание: тест Free → Dev → место → оплаченная → гость → платежи выключены → Free. */
    fun basis(real: SonarDeep.Subscription, signedIn: Boolean, testFree: Boolean): Basis = when {
        testFreeActive(real, signedIn, testFree) -> Basis.TestFree
        real.tier == SonarDeep.Tier.Dev -> Basis.Dev
        real.tier == SonarDeep.Tier.Deep -> if (real.seat) Basis.Seat else Basis.Paid
        !signedIn -> Basis.Guest
        real.enforced -> Basis.Free
        else -> Basis.PaymentsOff
    }

    /** Ключ перевода основания (русская строка). */
    fun basisKey(basis: Basis): String = when (basis) {
        Basis.Paid -> "Оплаченная подписка"
        Basis.Seat -> "Место в подписке"
        Basis.Dev -> "Dev"
        Basis.TestFree -> "Режим тестирования Free"
        Basis.PaymentsOff -> "Платежи выключены — ограничения сняты"
        Basis.Guest -> "Без входа — ограничения не действуют"
        Basis.Free -> "Бесплатный Sonar"
    }

    /** Предлагать покупку: оплата включена (`limits` в подписанном `/me`); без входа — не прячем. */
    fun paymentsOpen(real: SonarDeep.Subscription, signedIn: Boolean): Boolean = !signedIn || real.enforced

    /**
     * Пределы плейлистов / переноса для настоящих Free — ждут решения владельца (docs/DEEP.md); в режиме теста Free
     * действуют всегда. Менять в трёх местах: здесь, ПК `FREE_QUOTAS_LIVE`, iPhone `SonarDeep.freeQuotasLive`.
     */
    const val FREE_QUOTAS_LIVE = false

    /** Действуют ли пределы плейлистов / переноса (ПК `quotasOn`): тест Free — всегда; иначе — с [FREE_QUOTAS_LIVE], при оплате и без Deep. */
    fun quotasOn(sub: SonarDeep.Subscription, testing: Boolean, live: Boolean = FREE_QUOTAS_LIVE): Boolean =
        testing || (live && sub.enforced && !sub.unlimited)

    /** Можно ли создать ещё один свой плейлист (ПК `canCreatePlaylist`). Созданные сверх предела не трогаются. */
    fun canCreatePlaylist(count: Int, sub: SonarDeep.Subscription, quotas: Boolean): Boolean = sub.unlimited || !quotas || count < FREE_PLAYLISTS

    /** Сколько треков перенести за раз (ПК `importCap`). */
    fun importCap(total: Int, sub: SonarDeep.Subscription, quotas: Boolean): Int =
        if (sub.unlimited || !quotas) total else minOf(total, FREE_IMPORT_TRACKS)
}

/**
 * Режим «Тестировать как бесплатный пользователь» (ПК `lib/free-test.svelte.ts`, iPhone `DeepAccess`): только в памяти —
 * не настройки, не синк. Перезапуск, выход, смена аккаунта и `/me` без `dev` (или с неверной подписью) его сбрасывают:
 * `AccountStore.publish` зовёт [sync] на каждой смене состояния.
 */
object FreeTestMode {
    private val _owner = MutableStateFlow<String?>(null)

    /** Аккаунт, для которого режим включён; null — выключен. */
    val owner: StateFlow<String?> = _owner.asStateFlow()

    /** Ключ проверки подписи (тесты подставляют свой). */
    @Volatile var signingKey: String = SubscriptionSignature.PUBLIC_KEY

    /** Куда показать отказ в платном действии (тост приложения; тесты — свой). */
    @Volatile var notice: (String) -> Unit = {}

    fun activeFor(userId: String?): Boolean = _owner.value != null && _owner.value == userId

    /** Включить для вошедшего подтверждённого Dev; иначе ничего. → включился ли. */
    fun enable(user: AccountUser?): Boolean {
        if (user == null || !isVerifiedDev(user)) return false
        _owner.value = user.id
        return true
    }

    fun disable() {
        _owner.value = null
    }

    fun sync(user: AccountUser?) {
        val owner = _owner.value ?: return
        if (user == null || user.id != owner || !isVerifiedDev(user)) _owner.value = null
    }

    /** Причина отказа в функции Deep. */
    fun deepReason(testing: Boolean): String =
        if (testing) t("Режим тестирования Free: это только с Sonar Deep") else t("Только с Sonar Deep")

    /** Пределы плейлистов / переноса действуют сейчас для [user] (тест Free или включённые владельцем). */
    fun quotasOn(user: AccountUser?): Boolean = DeepAccess.quotasOn(SonarDeep.mine(user), testing = activeFor(user?.id))

    /** Пометка к отказу по пределу в тесте Free: для настоящих Free предел ещё не включён (docs/DEEP.md). */
    fun quotaTestNote(): String = t("Для всех этот предел ещё не включён — он действует только в режиме тестирования.")

    /** Ещё один свой плейлист можно; нельзя — причина в [notice]. */
    fun roomForPlaylist(count: Int, user: AccountUser?): Boolean {
        if (DeepAccess.canCreatePlaylist(count, SonarDeep.mine(user), quotasOn(user))) return true
        val n = mapOf("n" to DeepAccess.FREE_PLAYLISTS.toString())
        notice(
            if (activeFor(user?.id)) t("Режим тестирования Free: без Sonar Deep до {n} своих плейлистов", n) + " " + quotaTestNote()
            else t("Без Sonar Deep до {n} своих плейлистов", n),
        )
        return false
    }

    private fun isVerifiedDev(user: AccountUser): Boolean =
        SonarDeep.subscriptionOf(null, SubscriptionSignature.verified(user, signingKey)).tier == SonarDeep.Tier.Dev
}
