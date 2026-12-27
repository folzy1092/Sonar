package com.folzy.sonar.core.sync

import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.providers.Journal
import com.folzy.sonar.core.remote.RemoteSyncError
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
import kotlinx.coroutines.sync.Mutex

// Синк в приложении — порт `ios/Sonar/Core/Sync/SyncService.swift`: обмен раз в 2 минуты и через несколько секунд после своей
// правки. Сервер Sonar, если вошли, сервер включён и не офлайн-режим ([transport] не null); иначе — ничего (ни одного запроса).
// Если сервер недоступен, а «ПК для синка» выбран и привязан — обмен идёт с ПК по Wi‑Fi (`LANSyncTransport`; выбор — `RemoteGraph.syncTransportOrNull`).
// **Интервалы и порядок — как на iPhone.**
// Без Android: хранилища и сеть приходят параметрами, поэтому класс проверяется на JVM.
//
// Потоки: вызывать можно с любого. Правка хранилища приходит с потока, который её сделал (чаще главный) — `noteLocalChange`
// ничего не ждёт: сверка с журналом идёт в [scope], подряд идущие правки схлопываются в одну сверку.

/** Что показать в настройках: идёт ли обмен, когда был последний, чем кончился. Тексты ошибок — русские ключи для `t()`. */
data class SyncStatus(
    val syncing: Boolean = false,
    val lastSyncAt: Long? = null,
    val lastReport: SyncReport? = null,
    val lastError: String? = null,
    /** С кем был последний обмен (`SyncTransport.target`): `"server"` или `"lan:<id>"`; пока обменов не было — `null`. */
    val target: String? = null,
    val libraryPending: Int = 0,
    val playsPending: Int = 0,
)

class SyncService(
    private val scope: CoroutineScope,
    /** Движок — создаётся при первом запуске после входа; журнал живёт в файле. */
    private val makeEngine: () -> SyncEngine,
    /** С кем обмен сейчас; null — не с кем (нет входа, сервер выключен, офлайн-режим). */
    private val transport: () -> SyncTransport?,
    /** Подписаться на своё изменение хранилищ: при каждой правке звать переданное. */
    private val attach: (onChange: () -> Unit) -> Unit = {},
    /** Отписаться (выход из аккаунта). */
    private val detach: () -> Unit = {},
    private val log: Journal = Journal.None,
    private val interval: Long = INTERVAL_MS,
    private val debounce: Long = DEBOUNCE_MS,
    private val leaveWait: Long = LEAVE_WAIT_MS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Что делать с данными целиком — «Отправить на сервер» / «Получить с сервера» (SPEC §3.10). */
    enum class Whole { SEND, TAKE }

    private val lock = Any()
    private var engine: SyncEngine? = null
    private var loop: Job? = null
    private var soon: Job? = null

    /** Отложенный обмен ещё ждёт паузу (под [lock]): уже начавшийся обмен новой правкой не обрываем. */
    private var soonWaiting = false

    /** Обмен идёт — второй не начинаем. */
    private val exchange = Mutex()

    /** Обмен попросили, пока шёл другой: тот после себя сделает ещё один. */
    private val again = AtomicBoolean(false)

    /** Сверка с журналом уже заказана и ещё не началась — новую не заказываем. */
    private val scanQueued = AtomicBoolean(false)

    private val statusFlow = MutableStateFlow(SyncStatus())
    val status: StateFlow<SyncStatus> = statusFlow.asStateFlow()

    /** Неотправленных строк. */
    val pending: Int get() = engine?.pendingCount ?: 0

    /** Движок поднят (есть с кем синкаться и вошли). */
    val isRunning: Boolean get() = synchronized(lock) { loop != null }

    /** Поднять синк, если есть с кем; иначе — остановить. Можно звать повторно (вход, возврат в приложение). */
    fun start() {
        if (transport() == null) {
            stop()
            return
        }
        val created = synchronized(lock) {
            if (engine != null) null else makeEngine().also { engine = it }
        }
        // правка, пришедшая посреди приёма, не теряется: движок после приёма просит сверку
        created?.let { fresh -> fresh.onMissedLocalChange = { queueScan(fresh, onlyIfChanged = true) } }
        // пришедшее раньше, чем телефон научился это хранить, применяем сейчас; вне замка — хранилища зовут `noteLocalChange`
        created?.replayForeign()
        attach(::noteLocalChange)
        synchronized(lock) {
            if (loop != null) return
            loop = scope.launch {
                syncNow()
                while (isActive) {
                    delay(interval)
                    syncNow()
                }
            }
        }
    }

    /** Остановить цикл и отложенный обмен; журнал остаётся (вернёмся — `start`). */
    fun stop() {
        synchronized(lock) {
            loop?.cancel()
            loop = null
            soon?.cancel()
            soon = null
            soonWaiting = false
        }
    }

    /** Выход из аккаунта: журнал забывается (другой аккаунт — чистое слияние), данные на телефоне остаются. */
    fun stopAndForget() {
        stop()
        val old = synchronized(lock) {
            engine.also {
                engine = null
                statusFlow.value = SyncStatus()
            }
        }
        detach()
        old?.reset()
    }

    /** Выход и новый вход не могут вклиниться между проверкой владельца ответа и обновлением статуса. */
    private inline fun ifCurrent(current: SyncEngine?, update: () -> Unit): Boolean = synchronized(lock) {
        if (engine !== current) return false
        update()
        true
    }

    fun refreshPending() {
        val current = synchronized(lock) { engine } ?: return
        val count = current.pendingCount
        val plays = try {
            current.pendingPlays
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // Сбой чтения счётчика не меняет исход обмена.
            log.warn("синк: история временно недоступна")
            statusFlow.value.playsPending
        }
        ifCurrent(current) { statusFlow.update { it.copy(libraryPending = count, playsPending = plays) } }
    }

    suspend fun retry(group: SyncEngine.PendingGroup): Boolean {
        val current = synchronized(lock) { engine } ?: return false
        if (!exchange.tryLock()) return false
        try {
            val server = transport() ?: return false
            // Смена адресата сбрасывает курсоры. Её выполняет только полный обмен.
            if (statusFlow.value.target != server.target ||
                (group == SyncEngine.PendingGroup.Plays && !server.sendsPlays)) {
                server.close()
                return false
            }
            return exchangeOnce(current, server, group)
        } finally {
            exchange.unlock()
            if (again.getAndSet(false)) scheduleSoon()
        }
    }

    /**
     * Обмен сейчас (кнопка «Синхронизировать», «потянуть вниз» своего плейлиста). `false` — именно этот обмен не удался (не
     * прошлая ошибка); не с кем или уже идёт — `true`, показывать нечего. Просьба, пришедшая посреди идущего обмена (своя правка
     * после того, как он отправил своё), не теряется: идущий обмен после себя делает ещё один.
     */
    suspend fun syncNow(): Boolean {
        var ok = true
        do {
            val current = synchronized(lock) { engine } ?: return true
            val server = transport() ?: return true
            if (!exchange.tryLock()) {
                again.set(true)
                server.close()
                return ok
            }
            try {
                again.set(false)
                ok = exchangeOnce(current, server)
            } finally {
                exchange.unlock()
            }
        } while (ok && again.getAndSet(false))
        return ok
    }

    private suspend fun exchangeOnce(current: SyncEngine, server: SyncTransport, only: SyncEngine.PendingGroup? = null): Boolean {
        try {
            if (!ifCurrent(current) { statusFlow.update { it.copy(syncing = true, target = server.target) } }) return true
            if (only != null) {
                current.retry(only, server)
                ifCurrent(current) { statusFlow.update { it.copy(syncing = false) } }
                return true
            }
            current.use(server.target)
            val report = current.syncOnce(server)
            // вышли из аккаунта посреди обмена: «синхронизировано только что» показывать нельзя (статус уже сброшен)
            ifCurrent(current) {
                statusFlow.update { it.copy(syncing = false, lastSyncAt = clock(), lastReport = report, lastError = null) }
            }
            return true
        } catch (cancel: CancellationException) {
            ifCurrent(current) { statusFlow.update { it.copy(syncing = false) } }
            throw cancel
        } catch (error: Exception) {
            ifCurrent(current) {
                failed(error)
                // ПК отвязал телефон: не останавливаем уже другой сеанс.
                if (server.endsSyncing(error)) stop()
            }
            return false
        } finally {
            server.close()
            refreshPending()
        }
    }

    /**
     * Целиком: только с сервером Sonar. `false` — не удалось (текст — в `status.lastError`). Идущий обмен не прерывается:
     * тогда тоже `false` — человек нажал, а ничего не сделано.
     */
    suspend fun syncWhole(direction: Whole): Boolean {
        val current = synchronized(lock) { engine }
        val server = transport()
        if (current == null || server == null || server.target != TARGET_SERVER) { // ПК по Wi‑Fi целиком не умеет
            server?.close()
            ifCurrent(current) { statusFlow.update { it.copy(lastError = SyncError.SnapshotUnsupported.message) } }
            return false
        }
        if (!exchange.tryLock()) return false
        try {
            synchronized(lock) {
                if (engine !== current) return false
                statusFlow.update { it.copy(syncing = true) }
                cancelWaitingSoon()
            }
            current.use(TARGET_SERVER)
            val report = when (direction) {
                Whole.SEND -> current.sendAll(server)
                Whole.TAKE -> SyncReport(pulled = current.takeAll(server))
            }
            return ifCurrent(current) {
                statusFlow.update { it.copy(syncing = false, lastSyncAt = clock(), lastReport = report, lastError = null) }
            }
        } catch (cancel: CancellationException) {
            ifCurrent(current) { statusFlow.update { it.copy(syncing = false) } }
            throw cancel
        } catch (error: Exception) {
            ifCurrent(current) { failed(error) }
            return false
        } finally {
            exchange.unlock()
            server.close()
            refreshPending()
        }
    }

    private fun failed(error: Exception) {
        val text = (error as? RemoteSyncError)?.message?.let { t(it) }
            ?: t("Не удалось синхронизировать. Попробуй ещё раз.")
        log.warn("синк: обмен не прошёл: ${error.javaClass.simpleName}")
        statusFlow.update { it.copy(syncing = false, lastError = text) }
    }

    /**
     * Вернулись в приложение. Пока оно было в фоне, лайки с ПК ждали бы следующего круга (до 2 минут) — меняемся сразу. Синка
     * ещё нет (вошли, пока были в фоне) — `start` его поднимет.
     */
    fun appBecameActive() {
        scope.launch {
            start()
            syncNow()
        }
    }

    /**
     * Уходим в фон: своё неотправленное — сразу, иначе оно ждёт следующего открытия Sonar. Обмен уже идёт (отложенный после
     * правки или круг цикла) — не обрываем его, ждём (до [leaveWait]) и досылаем, если что-то осталось.
     */
    fun appWillLeave() {
        val current = synchronized(lock) { engine } ?: return
        if (current.pendingCount == 0 && !status.value.syncing) return
        scope.launch {
            if (!status.value.syncing) cancelWaitingSoon()
            var waited = 0L
            while (status.value.syncing && waited < leaveWait) {
                delay(LEAVE_POLL_MS)
                waited += LEAVE_POLL_MS
            }
            if (!status.value.syncing && current.pendingCount > 0) syncNow()
        }
    }

    /**
     * Человек сам убирает из Любимых много лайков разом (режим выбора, «Найти дубли»): защита от массового удаления на 10 минут
     * не действует (`SyncEngine.allowMassDelete`). Звать ДО удаления: правка уходит в журнал сразу. Окно — на любое снятие
     * пачкой (больше одного): сервер считает удаления за 10 минут суммарно. Менять в обоих местах: ПК открывает окно так же.
     */
    fun allowMassDelete(removing: Int) {
        if (removing <= 1) return
        synchronized(lock) { engine }?.allowMassDelete()
    }

    /** Своя правка в хранилище: в журнал (точное `client_ts`), отправка — через несколько секунд. */
    fun noteLocalChange() {
        val current = synchronized(lock) { engine } ?: return
        if (current.deferLocalChange()) return // идёт приём: сверка — сразу после него (`onMissedLocalChange`)
        queueScan(current, onlyIfChanged = false)
    }

    /**
     * Сверка с журналом в [scope], подряд идущие заказы схлопываются. [onlyIfChanged] — после приёма: хранилища при этом
     * шумят и без чужих правок (плейлисты уведомляют и на пришедшее), поэтому отправку заказываем, только если сверка нашла
     * свою правку.
     */
    private fun queueScan(current: SyncEngine, onlyIfChanged: Boolean) {
        if (!scanQueued.compareAndSet(false, true)) return
        scope.launch {
            scanQueued.set(false)
            if (synchronized(lock) { engine } !== current) return@launch // вышли, пока сверка ждала: движок сброшен
            val changed = try {
                current.scan()
            } catch (error: Exception) {
                log.warn("синк: сверка с журналом не прошла: ${error.javaClass.simpleName}")
                0
            }
            refreshPending()
            if (!onlyIfChanged || changed > 0) scheduleSoon()
        }
    }

    /** Отложенный обмен, который ещё ждёт паузу, не нужен — сейчас обмен и так будет. */
    private fun cancelWaitingSoon() {
        synchronized(lock) {
            if (soonWaiting) soon?.cancel()
            soonWaiting = false
        }
    }

    private fun scheduleSoon() {
        synchronized(lock) {
            if (loop == null) return // остановлен (вышли) — отправлять некому
            if (soonWaiting) soon?.cancel()
            soonWaiting = true
            soon = scope.launch {
                delay(debounce)
                synchronized(lock) { soonWaiting = false }
                syncNow()
            }
        }
    }

    companion object {
        /** С кем обмен — метка в журнале (`SyncTarget.server.tag`): сменилась — курсоры с нуля. */
        const val TARGET_SERVER = "server"

        /** Круг цикла — 2 минуты, как на iPhone. */
        const val INTERVAL_MS: Long = 120_000

        /** Пауза после своей правки до отправки — 4 секунды, как на iPhone. */
        const val DEBOUNCE_MS: Long = 4_000

        /** Сколько ждать идущий обмен при уходе в фон — 15 секунд, как на iPhone. */
        const val LEAVE_WAIT_MS: Long = 15_000

        private const val LEAVE_POLL_MS: Long = 200
    }
}
