import Foundation

/// Граница Network.framework: тесты проходят тот же транспорт, но сами доставляют события и таймауты.
@MainActor
protocol LANSyncBrowser: AnyObject {
    func start()
    func stop()
}

@MainActor
protocol LANSyncConnection: AnyObject {
    func start()
    func send(_ text: String)
    func cancel()
}

extension RemoteBrowser: LANSyncBrowser {}
extension RemoteConnection: LANSyncConnection {}

/// Синк с ПК по Wi‑Fi, пока не вошли в аккаунт Sonar (и перенос скачанного — `PCFileTransfer`): отдельная короткая связь пульта (`RemoteConnection`) на один обмен.
/// Находит ПК по id через Bonjour (или берёт адрес, по которому уже подключён пульт), входит ключом пульта
/// (`hello` → `welcome`) и шлёт `sync_push` / `sync_pull` (docs/API.md «Синк по Wi‑Fi»). Прослушивания не
/// шлёт: телефон отдаёт их только серверу Sonar, иначе они попали бы туда дважды. После обмена — `close()`.
@MainActor
final class LANSyncTransport: SyncTransport {
    static let findTimeout: Duration = .seconds(6)
    static let replyTimeout: Duration = .seconds(20)

    nonisolated var sendsPlays: Bool { false }

    private let pcID: String
    private let key: String
    private let device: RemoteDevice
    /// ПК, к которому пульт уже подключён: искать его в сети не нужно.
    private let known: RemotePC?

    typealias BrowserFactory = @MainActor (@escaping @MainActor ([RemotePC]) -> Void,
                                        @escaping @MainActor (String) -> Void) -> any LANSyncBrowser
    typealias ConnectionFactory = @MainActor (RemotePC, @escaping @MainActor (RemoteConnection.Event) -> Void) -> any LANSyncConnection
    typealias Sleep = @MainActor (Duration) async throws -> Void

    private let makeBrowser: BrowserFactory
    private let makeConnection: ConnectionFactory
    private let sleep: Sleep

    private var activeExchange: UUID?
    private var socketID: UUID?
    private var connection: (any LANSyncConnection)?
    private var browser: (any LANSyncBrowser)?
    private var finding: CheckedContinuation<RemotePC, Error>?
    private var findTimeoutTask: Task<Void, Never>?
    private struct ReplyWait {
        let reply: CheckedContinuation<RemoteSync.Reply, Error>
        let timeout: Task<Void, Never>
    }
    private var pending: [String: ReplyWait] = [:]
    private var helloID: String?
    private var loggedIn = false
    private var nextID = 0

    convenience init(pcID: String, key: String, device: RemoteDevice, known: RemotePC? = nil) {
        self.init(pcID: pcID, key: key, device: device, known: known,
                  makeBrowser: { RemoteBrowser(onChange: $0, onFail: $1) },
                  makeConnection: { RemoteConnection(to: $0, maxMessage: RemoteSync.maxMessage, onEvent: $1) },
                  sleep: { try await Task.sleep(for: $0) })
    }

    init(pcID: String, key: String, device: RemoteDevice, known: RemotePC?,
         makeBrowser: @escaping BrowserFactory, makeConnection: @escaping ConnectionFactory, sleep: @escaping Sleep) {
        self.pcID = pcID
        self.key = key
        self.device = device
        self.known = known?.id == pcID ? known : nil
        self.makeBrowser = makeBrowser
        self.makeConnection = makeConnection
        self.sleep = sleep
    }

    func push(_ ops: [SyncOp]) async throws -> SyncPushReply {
        try await exchange { token in
            try await open(token)
            guard case let .pushed(reply) = try await request(token, { RemoteSync.push(ops, id: $0) }) else {
                throw RemoteSyncError.badReply
            }
            return reply
        }
    }

    func pull(since: Int) async throws -> SyncPullReply {
        try await exchange { token in
            try await open(token)
            return try await RemoteSync.pullAll(since: since) { [self] from in
                guard case let .pulled(page, more) = try await request(token, { RemoteSync.pull(since: from, id: $0) }) else {
                    throw RemoteSyncError.badReply
                }
                return (page, more)
            }
        }
    }

    func plays(_ plays: [PlayUpload]) async throws -> Int { 0 }

    /// Страница скачанного на ПК (перенос файлов, docs/API.md «Перенос скачанного»).
    func fileList(from: Int) async throws -> (files: [PCFile], next: Int?) {
        try await exchange { token in
            try await open(token)
            guard case let .fileList(files, next) = try await request(token, { RemoteSync.fileList(from: from, id: $0) }) else {
                throw RemoteSyncError.badReply
            }
            return (files, next)
        }
    }

    /// Кусок файла с байта `offset`.
    func fileChunk(ref: String, offset: Int64) async throws -> PCFileChunk {
        try await exchange { token in
            try await open(token)
            guard case let .fileChunk(chunk) = try await request(token, { RemoteSync.fileGet(ref: ref, offset: offset, id: $0) }) else {
                throw RemoteSyncError.badReply
            }
            return chunk
        }
    }

    /// Закрыть связь; всё, что ещё ждёт ответа, — ошибкой.
    func close() {
        endExchange(RemoteSyncError.closed)
    }

    // MARK: - Один обмен

    /// SyncEngine и PCFileTransfer используют транспорт последовательно; сокет между их вызовами переиспользуется.
    private func exchange<T>(_ body: @MainActor (UUID) async throws -> T) async throws -> T {
        try Task.checkCancellation()
        guard activeExchange == nil else { throw RemoteSyncError.closed }
        let token = UUID()
        activeExchange = token
        defer { if activeExchange == token { activeExchange = nil } }
        return try await withTaskCancellationHandler {
            do {
                let value = try await body(token)
                try checkExchange(token)
                return value
            } catch {
                // Ответ/ошибка могли обогнать запланированный callback отмены на MainActor.
                if Task.isCancelled {
                    if activeExchange == token { endExchange(CancellationError()) }
                    throw CancellationError()
                }
                throw error
            }
        } onCancel: { [weak self] in
            Task { @MainActor in
                guard let self, self.activeExchange == token else { return }
                self.endExchange(CancellationError())
            }
        }
    }

    private func checkExchange(_ token: UUID) throws {
        try Task.checkCancellation()
        guard activeExchange == token else { throw RemoteSyncError.closed }
    }

    private func endExchange(_ error: Error) {
        activeExchange = nil
        finishFinding(.failure(error))
        disconnect(error)
    }

    // MARK: - Вход

    private func open(_ token: UUID) async throws {
        try checkExchange(token)
        if loggedIn, connection != nil { return }
        let pc = try await locate(token)
        try checkExchange(token)
        let socket = UUID()
        let connection = makeConnection(pc) { [weak self] event in
            self?.handle(event, socket: socket)
        }
        self.connection = connection
        socketID = socket
        let id = makeID()
        helloID = id
        do {
            _ = try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<RemoteSync.Reply, Error>) in
                waitForReply(id, continuation)
                connection.start()
            }
            try checkExchange(token)
            guard socketID == socket else { throw RemoteSyncError.closed }
            helloID = nil
            loggedIn = true
        } catch {
            if socketID == socket { disconnect(error) }
            throw error
        }
    }

    private func locate(_ token: UUID) async throws -> RemotePC {
        if let known { return known }
        return try await withCheckedThrowingContinuation { continuation in
            finding = continuation
            let id = pcID
            let browser = makeBrowser({ [weak self] pcs in
                guard let pc = pcs.first(where: { $0.id == id }) else { return }
                self?.found(.success(pc), in: token)
            }, { [weak self] _ in
                self?.found(.failure(RemoteSyncError.notFound), in: token)
            })
            self.browser = browser
            findTimeoutTask = timeout(after: Self.findTimeout) { [weak self] in
                self?.found(.failure(RemoteSyncError.notFound), in: token)
            }
            browser.start()
        }
    }

    private func found(_ result: Result<RemotePC, Error>, in token: UUID) {
        guard activeExchange == token else { return }
        finishFinding(result)
    }

    private func finishFinding(_ result: Result<RemotePC, Error>) {
        let continuation = finding
        let browser = browser
        finding = nil
        self.browser = nil
        findTimeoutTask?.cancel()
        findTimeoutTask = nil
        browser?.stop()
        continuation?.resume(with: result)
    }

    // MARK: - Запросы

    private func request(_ token: UUID, _ make: (String) -> String) async throws -> RemoteSync.Reply {
        try checkExchange(token)
        guard let connection, loggedIn else { throw RemoteSyncError.closed }
        let id = makeID()
        return try await withCheckedThrowingContinuation { continuation in
            waitForReply(id, continuation)
            connection.send(make(id))
        }
    }

    private func waitForReply(_ id: String, _ continuation: CheckedContinuation<RemoteSync.Reply, Error>) {
        let timer = timeout(after: Self.replyTimeout) { [weak self] in
            self?.resolve(id, .failure(RemoteSyncError.timeout))
        }
        pending[id] = ReplyWait(reply: continuation, timeout: timer)
    }

    private func timeout(after delay: Duration, _ action: @escaping @MainActor () -> Void) -> Task<Void, Never> {
        Task { [sleep] in
            do { try await sleep(delay) } catch { return }
            if !Task.isCancelled { action() }
        }
    }

    private func resolve(_ id: String, _ result: Result<RemoteSync.Reply, Error>) {
        guard let wait = pending.removeValue(forKey: id) else { return }
        wait.timeout.cancel()
        wait.reply.resume(with: result)
    }

    private func failAll(_ error: Error) {
        let waiting = pending
        pending = [:]
        for wait in waiting.values {
            wait.timeout.cancel()
            wait.reply.resume(throwing: error)
        }
    }

    private func makeID() -> String {
        nextID += 1
        return "s\(nextID)"
    }

    private func disconnect(_ error: Error) {
        let connection = connection
        self.connection = nil
        socketID = nil
        loggedIn = false
        helloID = nil
        failAll(error)
        connection?.cancel()
    }

    // MARK: - Связь

    private func handle(_ event: RemoteConnection.Event, socket: UUID) {
        guard socketID == socket else { return }
        switch event {
        case .ready:
            if let helloID {
                connection?.send(RemoteOutgoing.hello(device, key: key).encoded(id: helloID))
            }
        case let .message(text):
            received(text)
        case .closed:
            disconnect(RemoteSyncError.closed)
        }
    }

    private func received(_ text: String) {
        guard let (re, reply) = try? RemoteSync.decode(text) else { return }
        switch reply {
        case .other("welcome"):
            guard let helloID else { return }
            guard case let .welcome(pc)? = try? RemoteProtocol.decode(text).message, pc.id == pcID else {
                return resolve(helloID, .failure(RemoteSyncError.refused("wrong_pc")))
            }
            resolve(helloID, .success(reply))
        case .other("bye"):
            let unpaired = (try? RemoteProtocol.decode(text).message) == .bye(reason: "unpaired")
            failAll(unpaired ? RemoteSyncError.refused("not_paired") : RemoteSyncError.closed)
        case .other:
            // `state` приходит сразу после входа, `pong` — на чужой ping: синку не нужны
            break
        case let .error(code):
            if let re, pending[re] != nil {
                resolve(re, .failure(RemoteSyncError.refused(code)))
            } else {
                failAll(RemoteSyncError.refused(code))
            }
        case .pushed, .pulled, .fileList, .fileChunk:
            if let re { resolve(re, .success(reply)) }
        }
    }
}
