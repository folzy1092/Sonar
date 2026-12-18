package com.folzy.sonar.core.onboarding

import android.content.SharedPreferences
import com.folzy.sonar.core.account.AccountStore
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.providers.MusicCore
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

// Поток первого запуска на Android (docs/ONBOARDING.md §2–§3) — порт `ios/Sonar/Core/Onboarding/OnboardingStore.swift` и
// `OnboardingStore+Live.swift`: состояние поверх ядра. Кому и что показывать, решает только `OnboardingCore.startStep`; здесь —
// на каком шаге мы, создан ли аккаунт в этом потоке, ждём ли первый обмен с сервером. **Менять в обоих местах: ПК
// `windows/src/lib/onboarding.svelte.ts`, iPhone `OnboardingStore.swift`, Android — этот файл.** Экраны — `features/onboarding`
// (`OnboardingFlow`, шаги «аккаунт» и «сервис», слой подсказок `OnboardingTips`): читают [OnboardingStore.steps] и
// [OnboardingStore.state], зовут действия.
// Отличия от iPhone: состояние — `StateFlow` (на iPhone `@Observable`); источники отдают `changes` — когда пересчитать шаг
// (вход, выход, сервер, офлайн-режим); ожидание первого обмена — `Job` и `select`, а не `Task` и ворота.

/** То, что стор знает не сам: аккаунт, офлайн-режим, сервисы, первый обмен. Интерфейс — чтобы тестировать логику без сети и Keystore. */
interface OnboardingSources {
    val signedIn: Boolean

    /** Сервер Sonar включён в настройках (`server.enabled`): выключен — входа нет, шаг «аккаунт» не показываем. */
    val serverEnabled: Boolean

    /** Сервер ответил на `/health` при последней проверке. */
    val serverReachable: Boolean
    val offline: Boolean

    /**
     * Первый обмен с сервером после входа в этом запуске; `null` — входа не было (сессия поднята с диска) или обмена нет.
     * Входы в сервисы с других устройств приезжают после него (см. [FirstSyncSignal]).
     */
    val firstSync: Job?

    /** Новый вход: начать ждать первый обмен. Зовёт `AccountStore` синхронно, до публикации «вошёл» (см. [OnboardingHooks.beginFirstSync]). */
    fun beginFirstSync() = Unit

    /** Сигнал «пересчитай шаг»: вход, выход, ответ сервера, офлайн-режим. Первое значение — сразу при подписке. */
    val changes: Flow<Any?>

    /** Какие сервисы подключены на этом телефоне, по порядку реестра. */
    suspend fun connectedServices(): List<ServiceID>
}

/** Что `AccountStore` говорит потоку: регистрация началась / не удалась, сессия закончилась. Интерфейс — чтобы не было цикла зависимостей. */
interface OnboardingHooks {
    /** Регистрация начинается: метка «создан здесь» — до запроса, иначе шаг выберется раньше, чем придёт ответ. */
    fun markCreatedHere()

    /**
     * Новый вход (логин, регистрация, подтверждение по ссылке; не восстановление сессии с диска): начать ждать первый обмен.
     * Зовётся синхронно ДО того, как состояние станет «вошёл», — иначе [OnboardingStore.refresh] успеет прочитать «обмена нет» и не станет ждать.
     */
    fun beginFirstSync()

    /** Регистрация не удалась — метка снимается. */
    fun unmarkCreatedHere()

    /** Выход, отозванная сессия или бан: следующий вход решает заново. */
    fun reset()

    companion object {
        val None: OnboardingHooks = object : OnboardingHooks {
            override fun markCreatedHere() = Unit

            override fun unmarkCreatedHere() = Unit

            override fun beginFirstSync() = Unit

            override fun reset() = Unit
        }
    }
}

/** Где лежат `onboarding.done` и `onboarding.tips`: в приложении — `SharedPreferences` "settings", в тестах — память. */
interface OnboardingSettings {
    fun bool(key: String): Boolean

    fun string(key: String): String?

    fun setBool(key: String, value: Boolean)

    fun setString(key: String, value: String)
}

/** Рядом с остальными настройками телефона (`SharedPreferences` "settings"); значения по умолчанию — «не пройден», «ничего не видел». */
class PrefsOnboardingSettings(private val prefs: SharedPreferences) : OnboardingSettings {
    override fun bool(key: String): Boolean = try {
        prefs.getBoolean(key, false)
    } catch (_: ClassCastException) {
        false
    }

    override fun string(key: String): String? = try {
        prefs.getString(key, null)
    } catch (_: ClassCastException) {
        null
    }

    override fun setBool(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).apply()
    }

    override fun setString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }
}

/**
 * Снимок состояния потока. Неизменяемый: каждое действие кладёт новую копию в `StateFlow`.
 * [done] и [seenTips] — копия настроек: пишет их только стор.
 */
data class OnboardingState(
    /** Аккаунт создан в этом потоке (`register`): весь поток, а не «Показать, что где?». */
    val createdHere: Boolean = false,
    /** «Позже» на шаге 2: поток закрыт до следующего запуска, `done` не ставили. */
    val postponed: Boolean = false,
    /** Идёт ожидание первого обмена (≤ [OnboardingStore.SYNC_WAIT_MS]): экран держит загрузку, а не карточки. */
    val waitingSync: Boolean = false,
    /** Идёт повтор подсказок из «О приложении»: `done` на диске не трогаем, а потоку считаем его снятым — только в памяти. */
    val replay: Boolean = false,
    /** Какие сервисы подключены; `null` — ещё не читали. Единственное место подсчёта: экран шага 2 читает отсюда. */
    val connectedServices: List<ServiceID>? = null,
    /** Шаг, выбранный при первом чтении сервисов: дальше его меняет только человек, а не число подключённых. */
    val held: OnboardingCore.Step? = null,
    /** Первое чтение сервисов закончилось, шаг выбран. */
    val decided: Boolean = false,
    /** Значение `onboarding.done`. */
    val done: Boolean = false,
    /** Какие подсказки уже видел. */
    val seenTips: List<String> = emptyList(),
) {
    /** Сколько сервисов подключено; `null` — ещё не читали. */
    val connected: Int? get() = connectedServices?.size

    /** Поток этому входу не нужен: пройден на устройстве, а аккаунт не новый (новый получает весь поток). */
    val closed: Boolean get() = done && !createdHere

    /** «Дальше» на шаге 2 доступно, когда подключён хотя бы один сервис. */
    val canContinue: Boolean get() = OnboardingCore.canContinueFromService(connected ?: 0)
}

class OnboardingStore(
    private val sources: OnboardingSources,
    private val settings: OnboardingSettings,
    private val syncWaitMs: Long = SYNC_WAIT_MS,
) : OnboardingHooks {
    private val lock = Any()
    private val stateFlow = MutableStateFlow(
        OnboardingState(
            done = settings.bool(OnboardingCore.DONE_KEY),
            seenTips = OnboardingCore.parseSeenTips(settings.string(OnboardingCore.TIPS_KEY)),
        ),
    )

    /** Номер «жизни» потока (под [lock]): выход обнуляет состояние, а ждущий ответа [refresh] его не трогает. */
    private var generation = 0

    /** Будит ожидание первого обмена при выходе (под [lock]). */
    private var wakeUp: CompletableDeferred<Unit>? = null

    val state: StateFlow<OnboardingState> = stateFlow.asStateFlow()

    /** Шаг на экране при каждой перемене состояния или источников. См. [step]. */
    val steps: Flow<OnboardingCore.Step?> =
        combine(stateFlow, sources.changes) { snapshot, _ -> stepOf(snapshot) }.distinctUntilChanged()

    // --- что показывать

    /**
     * Шаг на экране. `null` — вошли, но ещё считаю (ждём сервисы или обмен): ничего не рисовать. [OnboardingCore.Step.Hidden] —
     * поток ничего не показывает.
     */
    val step: OnboardingCore.Step? get() = stepOf(stateFlow.value)

    val done: Boolean get() = stateFlow.value.done
    val closed: Boolean get() = stateFlow.value.closed
    val createdHere: Boolean get() = stateFlow.value.createdHere
    val postponed: Boolean get() = stateFlow.value.postponed
    val waitingSync: Boolean get() = stateFlow.value.waitingSync
    val replay: Boolean get() = stateFlow.value.replay
    val connectedServices: List<ServiceID>? get() = stateFlow.value.connectedServices
    val connected: Int? get() = stateFlow.value.connected

    /** Какие подсказки уже видел. Мусор в настройке — пустой список. */
    val seenTips: List<String> get() = stateFlow.value.seenTips

    /** «Дальше» на шаге 2 доступно, когда подключён хотя бы один сервис. */
    val canContinue: Boolean get() = stateFlow.value.canContinue

    /** Подсказки идут прямо сейчас. */
    val tipsOn: Boolean get() = step == OnboardingCore.Step.Tips

    /** Старому аккаунту показано «Показать, что где?» (ждёт ответа). */
    val offerOn: Boolean get() = step == OnboardingCore.Step.TipsOffer

    /** Можно ли запустить подсказки: вошёл и не офлайн-режим (правило ядра `startStep`). */
    val canShowTipsAgain: Boolean get() = sources.signedIn && !sources.offline

    private fun stepOf(snapshot: OnboardingState): OnboardingCore.Step? {
        val core = OnboardingCore.startStep(input(snapshot))
        if (!sources.signedIn || core == OnboardingCore.Step.Hidden) return core
        if (snapshot.postponed) return OnboardingCore.Step.Hidden
        if (!snapshot.decided) return null
        return snapshot.held ?: OnboardingCore.Step.Hidden
    }

    private fun input(snapshot: OnboardingState, offline: Boolean = sources.offline) = OnboardingCore.StartInput(
        signedIn = sources.signedIn,
        // сервер выключен — для потока он всё равно что не отвечает (как `AccountStore.gateRequired`)
        serverReachable = sources.serverEnabled && sources.serverReachable,
        isNewAccount = snapshot.createdHere,
        connectedServices = snapshot.connected ?: 0,
        done = snapshot.done && !snapshot.replay,
        offline = offline,
    )

    // --- регистрация

    override fun markCreatedHere() {
        stateFlow.update { it.copy(createdHere = true) }
    }

    override fun unmarkCreatedHere() {
        stateFlow.update { it.copy(createdHere = false) }
    }

    override fun beginFirstSync() = sources.beginFirstSync()

    // --- чтение сервисов

    /**
     * Прочитать сервисы. Первое чтение выбирает шаг (`startStep`). Вошли в уже существующий аккаунт и сервисов нет — входы с
     * других устройств приедут после первого обмена: ждём его (≤ [syncWaitMs]) и читаем ещё раз, чтобы не показать «Подключи
     * сервис» человеку, у которого всё уже подключено. Сбой обмена или таймаут — читаем как есть (карточки).
     */
    suspend fun refresh() {
        if (!sources.signedIn || stateFlow.value.closed) return
        val epoch = synchronized(lock) { generation }
        val first = sources.connectedServices()
        if (!ifCurrent(epoch) { it.copy(connectedServices = first) }) return
        val snapshot = stateFlow.value
        val sync = sources.firstSync
        if (!snapshot.decided && !snapshot.createdHere && first.isEmpty() && !sources.offline && sync != null) {
            if (!waitForSyncAndReread(epoch, sync)) return
        }
        decide(epoch)
    }

    /** `false` — пока ждали, вышли (состояние уже чужое, трогать его нельзя). */
    private suspend fun waitForSyncAndReread(epoch: Int, sync: Job): Boolean {
        val wake = CompletableDeferred<Unit>()
        val started = synchronized(lock) { (epoch == generation).also { current -> if (current) wakeUp = wake } }
        if (!started) return false
        ifCurrent(epoch) { it.copy(waitingSync = true) }
        try {
            withTimeoutOrNull(syncWaitMs) {
                select<Unit> {
                    sync.onJoin { }
                    wake.onAwait { }
                }
            }
        } finally {
            ifCurrent(epoch) { it.copy(waitingSync = false) }
        }
        if (!isCurrent(epoch)) return false
        val again = sources.connectedServices()
        return ifCurrent(epoch) { it.copy(connectedServices = again) }
    }

    private fun decide(epoch: Int) {
        ifCurrent(epoch) { snapshot ->
            if (snapshot.decided) return@ifCurrent snapshot
            // офлайн-режим на выбор шага не влияет: он только прячет поток (`step`), а выйдет человек из него — поток вернётся
            val chosen = OnboardingCore.startStep(input(snapshot, offline = false))
            val held = when (chosen) {
                OnboardingCore.Step.Service, OnboardingCore.Step.Tips, OnboardingCore.Step.TipsOffer -> chosen
                OnboardingCore.Step.Account, OnboardingCore.Step.Hidden -> snapshot.held
            }
            snapshot.copy(decided = true, held = held)
        }
    }

    private fun isCurrent(epoch: Int): Boolean = synchronized(lock) { epoch == generation }

    /** Записать новое состояние, только если поток не сбросили с тех пор, как [epoch] был взят. */
    private fun ifCurrent(epoch: Int, change: (OnboardingState) -> OnboardingState): Boolean = synchronized(lock) {
        if (epoch != generation) return@synchronized false
        stateFlow.update(change)
        true
    }

    // --- действия человека

    /** «Дальше» на шаге 2: новый аккаунт — подсказки сразу, старый — сначала предложение. */
    fun finishService() {
        stateFlow.update { snapshot ->
            if (snapshot.held != OnboardingCore.Step.Service || !snapshot.canContinue) return@update snapshot
            snapshot.copy(held = if (snapshot.createdHere) OnboardingCore.Step.Tips else OnboardingCore.Step.TipsOffer)
        }
    }

    /** «Позже» на шаге 2 (не новый аккаунт): закрыть поток до следующего запуска, `done` не ставим. */
    fun postpone() {
        stateFlow.update { snapshot ->
            if (snapshot.held != OnboardingCore.Step.Service || snapshot.createdHere) snapshot else snapshot.copy(postponed = true)
        }
    }

    /** Closing a replay from About must not skip the account's still-pending artist choice. */
    fun skipTips(onSkipFirstSetup: () -> Unit) {
        if (!tipsOn) return
        if (!replay) onSkipFirstSetup()
        finish()
    }

    /** Поток пройден или пропущен: больше не показывать. */
    fun finish() {
        settings.setBool(OnboardingCore.DONE_KEY, OnboardingCore.skipAll())
        stateFlow.update { it.copy(done = OnboardingCore.skipAll(), replay = false, held = null) }
    }

    // --- подсказки (шаг 3)

    /** «Показать» на предложении: подсказки начинаются. */
    fun acceptOffer() {
        stateFlow.update { if (it.held == OnboardingCore.Step.TipsOffer) it.copy(held = OnboardingCore.Step.Tips) else it }
    }

    /** «Не надо» на предложении: поток считается пройденным. */
    fun declineOffer() {
        if (stateFlow.value.held == OnboardingCore.Step.TipsOffer) finish()
    }

    /** Подсказка показана: запомнить (список без дублей, на диск — JSON-строкой). */
    fun markTipSeen(id: String) {
        val list = OnboardingCore.markSeen(stateFlow.value.seenTips, id)
        settings.setString(OnboardingCore.TIPS_KEY, OnboardingCore.encodeSeenTips(list))
        stateFlow.update { it.copy(seenTips = list) }
    }

    /** Следующая не показанная подсказка, чей элемент сейчас на экране; `null` — показывать нечего. */
    fun pickTip(visible: (String) -> Boolean): String? = OnboardingCore.nextTip(seenTips, visible)

    /** «Дальше»: подсказка показана. Дальше показывать нечего (остальные скрыты или кончились) — поток пройден. */
    fun advanceTip(id: String, visible: (String) -> Boolean) {
        if (stateFlow.value.held != OnboardingCore.Step.Tips) return
        markTipSeen(id)
        if (pickTip(visible) == null) finish()
    }

    /**
     * «Показать подсказки снова» в «О приложении»: забыть показанные, начать сразу. Повтор держится в памяти (`replay`, `held`),
     * `done` на диске остаётся: закрыли приложение посреди повтора — следующий запуск не вернёт плашку.
     */
    fun showTipsAgain() {
        if (!canShowTipsAgain) return
        settings.setString(OnboardingCore.TIPS_KEY, OnboardingCore.encodeSeenTips(emptyList()))
        stateFlow.update {
            it.copy(replay = true, postponed = false, decided = true, held = OnboardingCore.Step.Tips, seenTips = emptyList())
        }
    }

    /** Выход из аккаунта, отозванная сессия или бан: следующий вход решает заново. `done` и показанные подсказки остаются. */
    override fun reset() {
        val wake = synchronized(lock) {
            generation += 1
            val pending = wakeUp
            wakeUp = null
            stateFlow.update { OnboardingState(done = it.done, seenTips = it.seenTips) }
            pending
        }
        wake?.complete(Unit)
    }

    companion object {
        /** Сколько ждём первый обмен после входа: входы с других устройств приезжают после него. Дольше — показываем карточки. */
        const val SYNC_WAIT_MS = 8_000L

        /**
         * Какие сервисы подключены по статусу `MusicCore`, по порядку реестра (Spotify после YouTube Music, как на iPhone).
         * Чистая функция — для теста.
         */
        fun connectedIds(status: MusicCore.Status): List<ServiceID> = buildList {
            if (status.soundCloud != null) add(ServiceID.Sc)
            if (status.yandex != null) add(ServiceID.Ym)
            if (status.youtube != null) add(ServiceID.Yt)
            if (status.spotify != null) add(ServiceID.Sp)
        }
    }
}

/**
 * Первый обмен входами с сервером после входа в аккаунт (на iPhone — `AccountStore.firstSync`, первый круг `SyncService`).
 * На Android входы в сервисы с других устройств приезжают не синком медиатеки, а обменом `CredentialSyncer`, поэтому «первый
 * обмен» — его первый круг после входа: `AccountStore` зовёт [begin] через `OnboardingHooks.beginFirstSync` синхронно при новом входе, до
 * публикации «вошёл» (не при восстановлении сессии с диска, как на iPhone), `CredentialSyncer.onRoundDone` — [finish], выход — [clear]. Круг закончился с ошибкой тоже считается: ждём
 * не результата, а того, что ответ уже приехал или не приедет.
 */
class FirstSyncSignal {
    private val current = AtomicReference<CompletableDeferred<Unit>?>(null)

    /** Ждущая задача; `null` — входа в этом запуске не было или уже вышли. Завершается, когда круг кончился. */
    val job: Job? get() = current.get()

    /** Вошли: начинаем ждать. */
    fun begin() {
        current.set(CompletableDeferred())
    }

    /** Круг обмена кончился (успехом или нет). */
    fun finish() {
        current.get()?.complete(Unit)
    }

    /** Вышли: ждущим — отбой. */
    fun clear() {
        current.getAndSet(null)?.complete(Unit)
    }
}

/**
 * Настоящие источники для [OnboardingStore]: аккаунт и офлайн-режим приложения, сервисы из `MusicCore`. Подключено — то же,
 * что показывает «Сервисы»: есть сохранённый вход (без проверки сетью, поток первого запуска её не ждёт).
 */
class LiveOnboardingSources(
    private val account: AccountStore,
    private val music: MusicCore,
    private val firstSyncJob: () -> Job?,
    private val firstSyncBegin: () -> Unit = {},
    private val offlineState: StateFlow<Boolean>,
) : OnboardingSources {
    override val signedIn: Boolean get() = account.signedIn
    override val serverEnabled: Boolean get() = account.serverEnabled
    override val serverReachable: Boolean get() = account.reachable.value
    override val offline: Boolean get() = offlineState.value
    override val firstSync: Job? get() = firstSyncJob()

    override fun beginFirstSync() = firstSyncBegin()

    override val changes: Flow<Any?> =
        combine(account.state, account.reachable, account.gateRequired, offlineState) { _, _, _, _ -> }

    override suspend fun connectedServices(): List<ServiceID> {
        // вход читается с диска (Keystore) не сразу: до конца чтения статус пустой
        music.ready()
        return OnboardingStore.connectedIds(music.status.value)
    }
}
