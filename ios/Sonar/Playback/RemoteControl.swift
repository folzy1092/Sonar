import Foundation
import UIKit

/// Пульт: телефон управляет Sonar на ПК по Wi-Fi («Где играть» в полноэкранном плеере). Звук не
/// передаётся — только команды и то, что играет на ПК (протокол — `RemoteProtocol`, docs/API.md «Пульт»).
/// Ключ привязки к каждому ПК — в Связке ключей (`sonar.remote` / `key.<id ПК>`), код вводится один раз.
@MainActor
@Observable
final class RemoteControl {
    static let shared = RemoteControl()

    enum Phase: Equatable {
        case idle
        case connecting
        /// ПК ещё не знает телефон — нужен код с экрана ПК.
        case needsCode
        case connected
        case failed(String)
    }

    /// ПК с включённым пультом в этой сети (Bonjour).
    private(set) var pcs: [RemotePC] = []
    /// Выбранный ПК (`nil` — играет этот iPhone).
    private(set) var target: RemotePC?
    private(set) var phase: Phase = .idle
    /// Что играет на ПК; `receivedAt` — когда пришло (позицию досчитываем своими часами).
    private(set) var state: RemoteState? {
        didSet {
            if oldValue?.track?.ref != state?.track?.ref || oldValue?.device?.id != state?.device?.id {
                timelineGeneration &+= 1
            }
        }
    }
    private var timelineGeneration = 0
    // Потеря связи сохраняет картинку и ref. Их недостаточно для проверки
    // жеста после повторного подключения к тому же ПК.
    private var timelineConnectionEpoch = 0
    private(set) var receivedAt = Date()
    /// Код не подошёл / устарел — показываем под полем кода.
    private(set) var codeError: String?
    /// Поиск ПК не работает (обычно нет доступа к локальной сети).
    private(set) var browseFailed = false

    /// Режим пульта: плеер и мини-плеер показывают ПК, а не этот iPhone.
    /// Замер синхронизации комнат (ROOMS §4.1): телефон играет сам, не пересылая на ПК.
    /// Включили — пинг сразу раз в 2 с (RTT нужен с первой перемотки), выключили — снова раз в 20 с.
    var measuring = false {
        didSet { if measuring != oldValue, connection != nil { startPing() } }
    }
    var isActive: Bool { !PrivateSession.shared.active && target != nil && state != nil && !measuring }
    /// Последний замер «туда-обратно» до ПК по ping / pong, мс (для поправки на полпути).
    private(set) var rttMs: Double?
    @ObservationIgnored private var pingSentAt: Date?
    var isConnected: Bool { phase == .connected }
    private var pcSupportsQueueControls = false
    var canChangeQueueControls: Bool { isConnected && !measuring && pcSupportsQueueControls }
    var pcName: String { state?.device?.name ?? target?.name ?? "" }

    @ObservationIgnored private var browser: RemoteBrowser?
    @ObservationIgnored private var connection: RemoteConnection?
    /// Первое сообщение после открытия связи (`hello` или `pair`).
    @ObservationIgnored private var pending: RemoteOutgoing?
    @ObservationIgnored private var pingTask: Task<Void, Never>?
    /// Ждёт `welcome` / `paired` / `error` после `hello` / `pair`; снимается ответом, отключением и новой попыткой.
    @ObservationIgnored private var handshakeTask: Task<Void, Never>?
    /// Отложенный повтор `hello` после обрыва (`lost()`); снимается отключением и новой попыткой.
    @ObservationIgnored private var retryTask: Task<Void, Never>?
    /// Номер попытки подключения: таймер старой попытки не должен валить новую.
    @ObservationIgnored private var attempt = 0
    @ObservationIgnored private var retries = 0
    @ObservationIgnored private var nextID = 0

    private static let keychainService = "sonar.remote"
    private static let maxRetries = 3
    /// ПК не ответил на `hello` / `pair` — как `CONNECT_TIMEOUT_MS` у пульта на Android.
    nonisolated static let handshakeTimeout: Duration = .seconds(5)

    /// Истёк ли таймер рукопожатия: фаза всё ещё «подключаюсь» и попытка та же (чистая функция — для теста).
    nonisolated static func handshakeExpired(phase: Phase, startedAttempt: Int, currentAttempt: Int) -> Bool {
        phase == .connecting && startedAttempt == currentAttempt
    }

    /// Пора ли повторять `hello` после обрыва: всё ещё ждём повтор (`.connecting`, связи нет) и с тех пор
    /// не начиналась другая попытка (чистая функция — для теста).
    nonisolated static func retryDue(phase: Phase, hasConnection: Bool, scheduledAttempt: Int, currentAttempt: Int) -> Bool {
        phase == .connecting && !hasConnection && scheduledAttempt == currentAttempt
    }

    private init() {}

    // MARK: - Поиск

    func startBrowsing() {
        browseFailed = false
        if browser == nil {
            browser = RemoteBrowser(
                onChange: { [weak self] found in self?.found(found) },
                onFail: { [weak self] _ in self?.browseFailed = true }
            )
        }
        browser?.start()
    }

    func stopBrowsing() {
        browser?.stop()
    }

    private func found(_ list: [RemotePC]) {
        pcs = list
        if !list.isEmpty { browseFailed = false }
    }

    // MARK: - Выбор устройства

    /// Играть на этом iPhone: связь с ПК закрывается, музыка на ПК не останавливается.
    func useThisPhone() {
        disconnect()
        target = nil
        state = nil
        phase = .idle
        codeError = nil
    }

    /// Выбрали ПК: есть ключ — входим им, нет — просим код.
    func choose(_ pc: RemotePC) {
        guard !PrivateSession.shared.active else { return }
        guard pc != target || !isConnected else { return }
        disconnect()
        target = pc
        state = nil
        codeError = nil
        retries = 0
        if let key = Self.key(for: pc.id) {
            connect(.hello(Self.device, key: key))
        } else {
            phase = .needsCode
        }
    }

    /// Код с экрана ПК (6 цифр).
    func submit(code: String) {
        guard !PrivateSession.shared.active else { return }
        let code = RemoteProtocol.cleanCode(code)
        guard target != nil, RemoteProtocol.isCode(code) else { return }
        codeError = nil
        connect(.pair(Self.device, code: code))
    }

    /// QR с экрана ПК (`sonar://remote/pair?…`) — системная камера открывает ссылку.
    func pair(_ link: RemotePairLink) {
        guard !PrivateSession.shared.active else { return }
        disconnect()
        target = pcs.first { $0.id == link.pc.id } ?? link.pc
        state = nil
        codeError = nil
        retries = 0
        connect(.pair(Self.device, code: link.code))
    }

    /// Вернулись в приложение / открыли «Где играть» — связь с выбранным ПК потерялась, пробуем снова.
    func reconnectIfNeeded() {
        guard !PrivateSession.shared.active else { return }
        guard let pc = target, connection == nil, phase != .needsCode, let key = Self.key(for: pc.id) else { return }
        retries = 0
        connect(.hello(Self.device, key: key))
    }

    // MARK: - Команды

    func send(_ command: RemoteCommand) {
        guard !PrivateSession.shared.active else { return }
        guard !command.requiresQueueControls || canChangeQueueControls else { return }
        guard isConnected, let connection else {
            if target != nil { PlaybackEngine.shared.message = t("Нет связи с {name}", ["name": pcName]) }
            return
        }
        connection.send(RemoteOutgoing.command(command).encoded(id: messageID()))
        guess(command)
    }

    var timelineKey: RelativeTimelineScrub.Key? {
        guard isConnected, isActive, connection != nil, let state, state.duration > 0,
              let ref = state.track?.ref else { return nil }
        return .init(ref: ref, generation: timelineGeneration, connectionEpoch: timelineConnectionEpoch)
    }

    /// Проверка и отправка на главном акторе без await между ними.
    func sendTimelineSeek(to seconds: Double, from key: RelativeTimelineScrub.Key) {
        guard timelineKey == key, let state, seconds.isFinite else { return }
        let ms = Int((min(state.duration, max(0, seconds)) * 1000).rounded())
        send(.seek(ms: min(state.durationMs, ms)))
    }

    /// Список с трека index — на ПК: первый играет, следующие (до 49) уходят в очередь.
    /// `false` — пульт не включён, играет этот iPhone.
    func forward(_ list: [Track], from index: Int) -> Bool {
        guard isActive, list.indices.contains(index) else { return false }
        let first = list[index]
        send(.play(ref: first.ref, track: first))
        for track in list.dropFirst(index + 1).prefix(RemoteProtocol.queueLimit - 1) {
            send(.queueAdd(ref: track.ref, track: track, next: false))
        }
        return true
    }

    func forwardEnqueue(_ track: Track, next: Bool) -> Bool {
        guard isActive else { return false }
        send(.queueAdd(ref: track.ref, track: track, next: next))
        return true
    }

    func forwardWave() -> Bool {
        guard isActive else { return false }
        send(.playWave)
        return true
    }

    /// Позиция на ПК сейчас, секунды.
    func position(at now: Date) -> Double {
        state?.position(after: now.timeIntervalSince(receivedAt)) ?? 0
    }

    /// Сразу показываем ожидаемое (ПК пришлёт настоящее состояние следом).
    private func guess(_ command: RemoteCommand) {
        guard var next = state else { return }
        switch command {
        case .toggle:
            next.positionMs = Int(position(at: Date()) * 1000)
            next.playing.toggle()
        case let .seek(ms):
            next.positionMs = ms
        case let .volume(value):
            next.volume = value
        case let .like(ref, value) where ref == nil || ref == next.track?.ref:
            next.liked = value ?? !next.liked
        default:
            return
        }
        state = next
        receivedAt = Date()
    }

    // MARK: - Связь

    private func connect(_ first: RemoteOutgoing) {
        guard let pc = target else { return }
        disconnect()
        attempt += 1
        phase = .connecting
        pending = first
        let connection = RemoteConnection(to: pc) { [weak self] event in self?.handle(event) }
        self.connection = connection
        connection.start()
        // застрявший в .preparing NWConnection (нет ни .ready, ни .waiting, ни .failed) не оставит «Подключаюсь…» навсегда
        startHandshakeTimer()
    }

    private func disconnect() {
        timelineConnectionEpoch &+= 1
        pcSupportsQueueControls = false
        retryTask?.cancel()
        retryTask = nil
        pingTask?.cancel()
        pingTask = nil
        handshakeTask?.cancel()
        handshakeTask = nil
        rttMs = nil
        pingSentAt = nil
        connection?.cancel()
        connection = nil
        pending = nil
    }

    private func handle(_ event: RemoteConnection.Event) {
        switch event {
        case .ready:
            if let pending {
                connection?.send(pending.encoded(id: messageID()))
                startHandshakeTimer()
            }
            pending = nil
            startPing()
        case let .message(text):
            guard let decoded = try? RemoteProtocol.decode(text) else { return }
            handle(decoded.message)
        case .closed:
            lost()
        }
    }

    private func handle(_ message: RemoteIncoming) {
        switch message {
        case let .welcome(pc):
            loggedIn(pc)
        case let .paired(pc, key):
            guard RemoteProtocol.isKey(key) else { return failed(t("ПК прислал неверный ключ")) }
            Keychain.set(key, service: Self.keychainService, account: Self.keyAccount(pc.id))
            PlaybackEngine.shared.message = t("Привязан к {name}", ["name": pc.name])
            loggedIn(pc)
        case let .state(next):
            state = next
            receivedAt = Date()
        case let .error(code):
            refused(code)
        case .pong:
            if let sent = pingSentAt {
                let rtt = Date().timeIntervalSince(sent) * 1000
                // сглаживание с уклоном к меньшему: всплеск RTT — случайная задержка, а не длина пути
                rttMs = rttMs.map { min($0, rtt) * 0.5 + rtt * 0.5 } ?? rtt
                pingSentAt = nil
            }
        case let .bye(reason):
            closedByPC(reason)
        }
    }

    /// Каждая стадия подключения — не дольше `handshakeTimeout`: связь не открылась (служба пропала, адрес из QR не отвечает)
    /// или после `hello` / `pair` ответа нет (ПК завис, порт занят чужим процессом) — ошибка. Взводится в `connect()`
    /// и заново на `.ready`; снимается ответом, отключением и новой попыткой.
    private func startHandshakeTimer() {
        handshakeTask?.cancel()
        let started = attempt
        handshakeTask = Task { @MainActor [weak self] in
            try? await Task.sleep(for: Self.handshakeTimeout)
            guard !Task.isCancelled, let self,
                  Self.handshakeExpired(phase: self.phase, startedAttempt: started, currentAttempt: self.attempt) else { return }
            self.failed(t("Не удалось подключиться к {name}", ["name": self.target?.name ?? ""]))
        }
    }

    private func loggedIn(_ pc: RemotePCInfo) {
        handshakeTask?.cancel()
        handshakeTask = nil
        // без входа в аккаунт синк идёт с этим ПК (SyncService → LANSyncTransport)
        RemoteSyncPC.save(RemoteSyncPC(id: pc.id, name: pc.name))
        SyncService.shared.start()
        pcSupportsQueueControls = pc.supportsQueueControls
        phase = .connected
        retries = 0
        codeError = nil
        // на ПК ещё ничего не играло — состояние не придёт, показываем пустой плеер ПК
        if state == nil { state = RemoteState(track: nil, device: .init(id: pc.id, name: pc.name, kind: "pc")) }
        PlaybackEngine.shared.suspendForRemoteControl()
    }

    /// Ответ `error`: до входа — код или ключ не подошли, после — команда не выполнилась.
    private func refused(_ code: String) {
        let text = t(RemoteErrorText.russian(code))
        guard phase == .connecting else {
            PlaybackEngine.shared.message = text
            return
        }
        disconnect()
        switch code {
        case "not_paired":
            if let pc = target {
                Keychain.set(nil, service: Self.keychainService, account: Self.keyAccount(pc.id))
                RemoteSyncPC.forget(pc.id)
            }
            state = nil
            phase = .needsCode
        case "bad_code", "no_code", "code_expired", "code_burned":
            // код из QR — листа «Где играть» может не быть на экране, поэтому и всплывашкой
            codeError = text
            phase = .needsCode
            PlaybackEngine.shared.message = text
        default:
            failed(text)
        }
    }

    private func closedByPC(_ reason: String) {
        disconnect()
        state = nil
        if reason == "unpaired", let pc = target {
            Keychain.set(nil, service: Self.keychainService, account: Self.keyAccount(pc.id))
            RemoteSyncPC.forget(pc.id)
            phase = .needsCode
            PlaybackEngine.shared.message = t("{name} отвязал этот телефон", ["name": pc.name])
        } else {
            failed(t("На ПК выключили пульт"))
        }
    }

    /// Связь оборвалась сама: после входа пробуем вернуться (Wi-Fi моргнул), иначе — ошибка.
    private func lost() {
        let wasIn = phase == .connected || state != nil
        disconnect()
        guard let pc = target, wasIn, retries < Self.maxRetries, let key = Self.key(for: pc.id) else {
            if phase == .connecting || phase == .connected {
                failed(t("Не удалось подключиться к {name}", ["name": target?.name ?? ""]))
            }
            return
        }
        retries += 1
        phase = .connecting
        let delay = Double(retries)
        let scheduled = attempt
        retryTask = Task { @MainActor [weak self] in
            try? await Task.sleep(for: .seconds(delay))
            guard !Task.isCancelled, let self, self.target == pc,
                  Self.retryDue(phase: self.phase, hasConnection: self.connection != nil,
                                scheduledAttempt: scheduled, currentAttempt: self.attempt) else { return }
            self.connect(.hello(Self.device, key: key))
        }
    }

    private func failed(_ text: String) {
        disconnect()
        let hadState = state != nil
        state = nil
        phase = .failed(text)
        if hadState { PlaybackEngine.shared.message = text }
    }

    private func startPing() {
        pingTask?.cancel()
        pingTask = Task { [weak self] in
            var first = self?.measuring == true   // замер: первый ping — сразу
            while !Task.isCancelled {
                if !first { try? await Task.sleep(for: .seconds(self?.measuring == true ? 2 : RemoteProtocol.pingInterval)) }
                first = false
                guard let self, !Task.isCancelled, let connection = self.connection else { return }
                self.pingSentAt = Date()
                connection.send(RemoteOutgoing.ping.encoded(id: self.messageID()))
            }
        }
    }

    private func messageID() -> String {
        nextID += 1
        return "i\(nextID)"
    }

    // MARK: - Связка ключей

    private static func keyAccount(_ pcID: String) -> String { "key.\(pcID)" }

    /// Ключ входа к этому ПК (пульт и синк по Wi‑Fi — `LANSyncTransport`).
    static func key(for pcID: String) -> String? {
        Keychain.string(service: keychainService, account: keyAccount(pcID)).flatMap { RemoteProtocol.isKey($0) ? $0 : nil }
    }

    /// Этот телефон для ПК: постоянный id (из Связки ключей) и имя устройства.
    static var device: RemoteDevice {
        RemoteDevice(id: deviceID(), name: RemoteProtocol.cleanName(UIDevice.current.name))
    }

    private static func deviceID() -> String {
        if let id = Keychain.string(service: keychainService, account: "device"), RemoteProtocol.isDeviceID(id) { return id }
        let id = UUID().uuidString.lowercased()
        Keychain.set(id, service: keychainService, account: "device")
        return id
    }
}
