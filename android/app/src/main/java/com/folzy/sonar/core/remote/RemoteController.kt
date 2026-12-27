package com.folzy.sonar.core.remote

import com.folzy.sonar.playback.privateListening
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

// Пульт: телефон управляет Sonar на ПК по Wi‑Fi («Где играть» в полноэкранном плеере). Звук не передаётся — только команды и то,
// что играет на ПК (протокол — `RemoteProtocol`, docs/API.md «Пульт»). Порт `ios/Sonar/Playback/RemoteControl.swift`: тот же
// автомат состояний (поиск → выбор → ключ или код → вход → состояние ПК), те же повторные входы и те же тексты. Ключ привязки к
// каждому ПК — в `RemoteVault` (SecretStore), код вводится один раз.
//
// Что пульт не знает о приложении, приходит параметрами: [notice] — всплывающая строка (на iPhone `PlaybackEngine.message`),
// [isLocalPlaying] / [pauseLocal] — этот телефон замолкает, когда управление перешло на ПК, [onPaired] — поднять синк с ПК.
// Потоки: события связи — с потока ввода-вывода, команды — с любого; состояние под одним замком, а всё наружу ([notice],
// [onPaired], запуск связи) уходит после его снятия, чтобы обратные вызовы не могли встать в очередь за замком.

class RemoteController(
    private val scope: CoroutineScope,
    private val connector: RemoteConnector,
    private val browserFactory: RemoteBrowserFactory,
    private val vault: RemoteVault,
    /** Имя этого телефона для списка устройств на ПК. */
    private val deviceName: () -> String,
    /** Всплывающая строка поверх экрана (уже переведённая). */
    private val notice: (String) -> Unit,
    private val isLocalPlaying: () -> Boolean = { false },
    private val pauseLocal: () -> Unit = {},
    /** Вошли в ПК: синк с ним (без аккаунта) можно поднимать. */
    private val onPaired: () -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    private val retryDelayMs: (attempt: Int) -> Long = { it * 1000L },
    /** Где читаем ключи привязки: Keystore — десятки миллисекунд, на главном потоке (команды зовёт экран) нельзя. */
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val uiFlow = MutableStateFlow(RemoteUiState())
    val ui: StateFlow<RemoteUiState> = uiFlow.asStateFlow()

    private val lock = Any()
    private val outbox = ArrayList<() -> Unit>()
    private var browser: RemoteBrowser? = null
    private var connection: RemoteConnection? = null

    /** Первое сообщение после открытия связи (`hello` или `pair`). */
    private var first: RemoteOutgoing? = null
    private var pingJob: Job? = null
    private var pingSentAt: Long? = null
    private var retries = 0
    private var nextId = 0

    /** Номер связи: события старой, уже заменённой, не должны трогать состояние новой. */
    private var generation = 0

    // MARK: - Поиск

    fun startBrowsing(): Unit = locked {
        uiFlow.update { it.copy(browseFailed = false) }
        val search = browser ?: browserFactory.create().also { browser = it }
        // поиск стартует вне замка: его колбэки сами возьмут замок
        later {
            search.start(
                onChange = { list -> locked { uiFlow.update { it.copy(pcs = list, browseFailed = if (list.isEmpty()) it.browseFailed else false) } } },
                onFail = { locked { uiFlow.update { it.copy(browseFailed = true) } } },
            )
        }
    }

    fun stopBrowsing(): Unit = locked { browser?.let { search -> later { search.stop() } } }

    // MARK: - Выбор устройства

    /** Играть на этом телефоне: связь с ПК закрывается, музыка на ПК не останавливается. */
    fun useThisPhone(): Unit = locked {
        disconnect()
        uiFlow.update { it.copy(target = null, state = null, phase = RemotePhase.Idle, codeError = null) }
    }

    /** Выбрали ПК: есть ключ — входим им, нет — просим код. */
    fun choose(pc: RemotePC): Unit = locked {
        if (privateListening.active) return@locked
        val now = uiFlow.value
        if (pc == now.target && now.isConnected) return@locked
        disconnect()
        uiFlow.update { it.copy(target = pc, state = null, codeError = null) }
        retries = 0
        setPhase(RemotePhase.Connecting)
        connectAsync {
            val key = vault.key(pc.id)
            if (key != null) RemoteOutgoing.Hello(vault.device(deviceName()), key) else null
        }
    }

    /** Код с экрана ПК (6 цифр). */
    fun submit(code: String): Unit = locked {
        val clean = RemoteProtocol.cleanCode(code)
        if (uiFlow.value.target == null || !RemoteProtocol.isCode(clean)) return@locked
        uiFlow.update { it.copy(codeError = null) }
        disconnect()
        setPhase(RemotePhase.Connecting)
        connectAsync { RemoteOutgoing.Pairing(vault.device(deviceName()), clean) }
    }

    /** QR с экрана ПК (`sonar://remote/pair?…`). */
    fun pair(link: RemotePairLink): Unit = locked {
        if (privateListening.active) return@locked
        disconnect()
        val seen = uiFlow.value.pcs.firstOrNull { it.id == link.pc.id } ?: link.pc
        uiFlow.update { it.copy(target = seen, state = null, codeError = null) }
        retries = 0
        setPhase(RemotePhase.Connecting)
        connectAsync { RemoteOutgoing.Pairing(vault.device(deviceName()), link.code) }
    }

    /** Вернулись в приложение / открыли «Где играть» — связь с выбранным ПК потерялась, пробуем снова. */
    fun reconnectIfNeeded(): Unit = locked {
        if (privateListening.active) return@locked
        val pc = uiFlow.value.target ?: return@locked
        if (connection != null || uiFlow.value.phase == RemotePhase.NeedsCode) return@locked
        retries = 0
        val mine = generation
        // ключа нет — молча остаёмся как были (раньше так же)
        scope.launch(io) {
            val key = vault.key(pc.id) ?: return@launch
            val hello = RemoteOutgoing.Hello(vault.device(deviceName()), key)
            locked { if (mine == generation && connection == null) connect(hello) }
        }
    }

    /** Замер комнат включён — пинг сразу раз в 2 с; выключен — снова раз в 20 с. */
    fun setMeasuring(on: Boolean): Unit = locked {
        if (uiFlow.value.measuring == on) return@locked
        uiFlow.update { it.copy(measuring = on) }
        if (connection != null) startPing()
    }

    /** Закрыть всё (выход из приложения, тесты). */
    fun shutdown(): Unit = locked {
        disconnect()
        browser?.let { search -> later { search.stop() } }
        browser = null
    }

    // MARK: - Команды

    fun send(command: RemoteCommand): Unit = locked { sendLocked(command) }

    internal fun seekTimeline(
        deviceId: String, ref: String, positionMs: Int, durationMs: Int, epoch: Int,
    ): Boolean = locked {
        val now = uiFlow.value
        val state = now.state ?: return@locked false
        if (now.target?.id != deviceId || state.track?.ref != ref || durationMs <= 0 || state.durationMs != durationMs ||
            !now.isConnected || connection == null || epoch != generation || now.timelineConnectionEpoch != epoch
        ) return@locked false
        sendLocked(RemoteCommand.Seek(positionMs.coerceIn(0, state.durationMs)))
        true
    }

    private fun sendLocked(command: RemoteCommand) {
        val now = uiFlow.value
        val current = connection
        if (!now.isConnected || current == null) {
            if (now.target != null) later { notice(t("Нет связи с {name}", mapOf("name" to now.pcName))) }
            return
        }
        current.send(RemoteOutgoing.Command(command).encoded(messageId()))
        guess(command)
    }

    /** Список с трека [index] — на ПК: первый играет, следующие (до 49) уходят в очередь. `false` — пульт не включён, играет этот телефон. */
    fun forward(list: List<Track>, index: Int): Boolean = locked {
        if (!uiFlow.value.isActive || index !in list.indices) return@locked false
        forwarding {
            val head = list[index]
            sendLocked(RemoteCommand.Play(head.ref, head))
            for (track in list.drop(index + 1).take(RemoteProtocol.QUEUE_LIMIT - 1)) {
                sendLocked(RemoteCommand.QueueAdd(track.ref, track, next = false))
            }
        }
    }

    fun forwardEnqueue(track: Track, next: Boolean): Boolean = locked {
        if (!uiFlow.value.isActive) return@locked false
        forwarding { sendLocked(RemoteCommand.QueueAdd(track.ref, track, next)) }
    }

    fun forwardAppend(tracks: List<Track>): Boolean = locked {
        if (!uiFlow.value.isActive) return@locked false
        forwarding { tracks.forEach { sendLocked(RemoteCommand.QueueAdd(it.ref, it, false)) } }
    }

    fun forwardWave(): Boolean = locked {
        if (!uiFlow.value.isActive) return@locked false
        forwarding { sendLocked(RemoteCommand.PlayWave) }
    }

    /**
     * Пульт включён: один раз проверяем связь. Есть — [send]; оборвалась (идёт возврат) — одна подсказка вместо пачки из
     * 50 команд и 50 тостов. В обоих случаях `true`: телефон молчит, как на iPhone (`RemoteControl.forward`).
     */
    private fun forwarding(send: () -> Unit): Boolean {
        val now = uiFlow.value
        if (now.isConnected && connection != null) {
            send()
        } else {
            later { notice(t("Нет связи с {name}", mapOf("name" to now.pcName))) }
        }
        return true
    }

    /** Сразу показываем ожидаемое (ПК пришлёт настоящее состояние следом). */
    private fun guess(command: RemoteCommand) {
        val now = uiFlow.value
        val current = now.state ?: return
        val stamp = clock()
        val next = when (command) {
            RemoteCommand.Toggle -> current.copy(positionMs = (now.positionSeconds(stamp) * 1000).toInt(), playing = !current.playing)
            is RemoteCommand.Seek -> current.copy(positionMs = command.ms)
            is RemoteCommand.Volume -> current.copy(volume = command.value)
            is RemoteCommand.Like ->
                if (command.ref == null || command.ref == current.track?.ref) current.copy(liked = command.value ?: !current.liked) else return
            else -> return
        }
        uiFlow.update { it.copy(state = next, receivedAtMs = stamp) }
    }

    // MARK: - Связь

    private fun connect(firstMessage: RemoteOutgoing) {
        val pc = uiFlow.value.target ?: return
        disconnect()
        setPhase(RemotePhase.Connecting)
        first = firstMessage
        generation += 1
        val mine = generation
        val created = connector.create(pc, RemoteProtocol.MAX_MESSAGE) { event -> locked { if (mine == generation) handle(event) } }
        connection = created
        later { created.start() } // после снятия замка: связь может ответить сразу
    }

    /**
     * Войти: сообщение для входа готовит [build] на IO (ключи в Keystore), потом, если за это время выбор не менялся,
     * связь открывается. `null` — ключа нет, нужен код. Звать под замком, после `disconnect()`.
     */
    private fun connectAsync(build: () -> RemoteOutgoing?) {
        val mine = generation
        scope.launch(io) {
            val message = build()
            locked {
                if (mine != generation) return@locked
                if (message == null) setPhase(RemotePhase.NeedsCode) else connect(message)
            }
        }
    }

    private fun disconnect() {
        pingJob?.cancel()
        pingJob = null
        pingSentAt = null
        uiFlow.update { it.copy(rttMs = null, timelineConnectionEpoch = null) }
        connection?.cancel()
        connection = null
        first = null
        generation += 1
    }

    private fun handle(event: RemoteEvent) {
        when (event) {
            RemoteEvent.Ready -> {
                first?.let { connection?.send(it.encoded(messageId())) }
                first = null
                startPing()
            }
            is RemoteEvent.Message -> {
                val decoded = try {
                    RemoteProtocol.decode(event.text)
                } catch (_: RemoteDecodeError) {
                    return
                }
                handle(decoded.message)
            }
            is RemoteEvent.Closed -> lost()
        }
    }

    private fun handle(message: RemoteIncoming) {
        when (message) {
            is RemoteIncoming.Welcome -> loggedIn(message.pc)
            is RemoteIncoming.Paired -> {
                if (!vault.saveKey(message.pc.id, message.key)) return failed(t("ПК прислал неверный ключ"))
                later { notice(t("Привязан к {name}", mapOf("name" to message.pc.name))) }
                loggedIn(message.pc)
            }
            is RemoteIncoming.State -> uiFlow.update {
                it.copy(
                    state = message.state,
                    receivedAtMs = clock(),
                    timelineConnectionEpoch = if (it.isConnected) generation else null,
                )
            }
            is RemoteIncoming.Error -> refused(message.code)
            RemoteIncoming.Pong -> pong()
            is RemoteIncoming.Bye -> closedByPC(message.reason)
        }
    }

    private fun pong() {
        val sent = pingSentAt ?: return
        val rtt = (clock() - sent).toDouble()
        // сглаживание с уклоном к меньшему: всплеск RTT — случайная задержка, а не длина пути
        uiFlow.update { it.copy(rttMs = it.rttMs?.let { old -> minOf(old, rtt) * 0.5 + rtt * 0.5 } ?: rtt) }
        pingSentAt = null
    }

    private fun loggedIn(pc: RemotePCInfo) {
        // без входа в аккаунт синк идёт с этим ПК (SyncService → LANSyncTransport)
        vault.saveSyncPC(RemoteSyncPC(pc.id, pc.name))
        later(onPaired)
        retries = 0
        uiFlow.update {
            it.copy(
                phase = RemotePhase.Connected,
                codeError = null,
                // на ПК ещё ничего не играло — состояние не придёт, показываем пустой плеер ПК
                state = it.state ?: RemoteState(device = RemoteState.Device(pc.id, pc.name, "pc")),
            )
        }
        later { if (isLocalPlaying()) pauseLocal() }
    }

    /** Ответ `error`: до входа — код или ключ не подошли, после — команда не выполнилась. */
    private fun refused(code: String) {
        val text = t(RemoteErrorText.russian(code))
        if (uiFlow.value.phase != RemotePhase.Connecting) {
            later { notice(text) }
            return
        }
        disconnect()
        when (code) {
            "not_paired" -> {
                uiFlow.value.target?.let { vault.forget(it.id) }
                uiFlow.update { it.copy(state = null, phase = RemotePhase.NeedsCode) }
            }
            // код из QR — листа «Где играть» может не быть на экране, поэтому и всплывашкой
            "bad_code", "no_code", "code_expired", "code_burned" -> {
                uiFlow.update { it.copy(codeError = text, phase = RemotePhase.NeedsCode) }
                later { notice(text) }
            }
            else -> failed(text)
        }
    }

    private fun closedByPC(reason: String) {
        disconnect()
        val pc = uiFlow.value.target
        uiFlow.update { it.copy(state = null) }
        if (reason == "unpaired" && pc != null) {
            vault.forget(pc.id)
            setPhase(RemotePhase.NeedsCode)
            later { notice(t("{name} отвязал этот телефон", mapOf("name" to pc.name))) }
        } else {
            failed(t("На ПК выключили пульт"))
        }
    }

    /** Связь оборвалась сама: после входа пробуем вернуться (Wi‑Fi моргнул), иначе — ошибка. */
    private fun lost() {
        val now = uiFlow.value
        val wasIn = now.phase == RemotePhase.Connected || now.state != null
        disconnect()
        val pc = now.target
        val key = pc?.let { vault.key(it.id) }
        if (pc == null || !wasIn || retries >= MAX_RETRIES || key == null) {
            if (now.phase == RemotePhase.Connecting || now.phase == RemotePhase.Connected) {
                failed(t("Не удалось подключиться к {name}", mapOf("name" to (pc?.name ?: ""))))
            }
            return
        }
        retries += 1
        setPhase(RemotePhase.Connecting)
        val wait = retryDelayMs(retries)
        scope.launch {
            delay(wait)
            locked {
                val current = uiFlow.value
                if (current.target == pc && connection == null && current.phase == RemotePhase.Connecting) {
                    connect(RemoteOutgoing.Hello(vault.device(deviceName()), key))
                }
            }
        }
    }

    private fun failed(text: String) {
        disconnect()
        val hadState = uiFlow.value.state != null
        uiFlow.update { it.copy(state = null, phase = RemotePhase.Failed(text)) }
        if (hadState) later { notice(text) }
    }

    private fun startPing() {
        pingJob?.cancel()
        val mine = generation
        pingJob = scope.launch {
            var firstPing = uiFlow.value.measuring // замер: первый ping — сразу
            while (isActive) {
                if (!firstPing) delay(if (uiFlow.value.measuring) MEASURE_PING_MS else RemoteProtocol.PING_INTERVAL_MS)
                firstPing = false
                val stop = locked {
                    val current = connection
                    if (mine != generation || current == null) return@locked true
                    pingSentAt = clock()
                    current.send(RemoteOutgoing.Ping.encoded(messageId()))
                    false
                }
                if (stop) return@launch
            }
        }
    }

    private fun setPhase(phase: RemotePhase) = uiFlow.update { it.copy(phase = phase) }

    private fun messageId(): String = "i${++nextId}"

    // MARK: - Замок

    /** Отложить до снятия замка: обратные вызовы и запуск связи. */
    private fun later(action: () -> Unit) {
        outbox.add(action)
    }

    private fun <T> locked(block: () -> T): T {
        val result: T
        val tail: List<() -> Unit>
        synchronized(lock) {
            result = block()
            tail = outbox.toList()
            outbox.clear()
        }
        tail.forEach { it() }
        return result
    }

    companion object {
        /** Столько раз пробуем вернуться после обрыва связи. */
        const val MAX_RETRIES = 3

        /** Пинг во время замера комнат: RTT нужен с первой перемотки. */
        const val MEASURE_PING_MS = 2_000L
    }
}
