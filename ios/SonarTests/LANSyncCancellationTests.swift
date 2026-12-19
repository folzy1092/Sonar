import XCTest
@testable import Sonar

@MainActor
final class LANSyncCancellationTests: XCTestCase {
    func testAlreadyCancelledDoesNotStartDiscovery() async throws {
        let wire = Wire()
        defer { wire.transport.close() }
        let run = wire.pull(cancelBeforeStart: true)
        try await assertCancelled(run)
        XCTAssertTrue(wire.browsers.isEmpty)
        XCTAssertTrue(wire.sockets.isEmpty)
    }

    func testCancelDiscoveryStopsBrowserAndIgnoresOldResults() async throws {
        let wire = Wire()
        defer { wire.transport.close() }
        let old = wire.pull()
        let browser = try await wire.browserStarted.next()
        old.task.cancel()
        try await assertCancelled(old)
        XCTAssertEqual(browser.stops, 1)
        XCTAssertTrue(wire.sockets.isEmpty)

        let next = wire.pull()
        let newBrowser = try await wire.browserStarted.next()
        browser.onFail("late")
        browser.onChange([wire.pc])
        XCTAssertEqual(newBrowser.stops, 0)
        XCTAssertTrue(wire.sockets.isEmpty)
        newBrowser.onChange([wire.pc])
        let socket = try await wire.socketStarted.next()
        try await complete(next, on: socket)
        XCTAssertEqual(newBrowser.stops, 1)
    }

    func testCancelBeforeReadyAndLateSocketEventsCannotAffectReplacement() async throws {
        let wire = Wire(known: true)
        defer { wire.transport.close() }
        let old = wire.pull()
        let oldSocket = try await wire.socketStarted.next()
        old.task.cancel()
        try await assertCancelled(old)
        XCTAssertEqual(oldSocket.cancels, 1)
        XCTAssertTrue(oldSocket.messages.isEmpty)

        let next = wire.pull()
        let socket = try await wire.socketStarted.next()
        oldSocket.event(.ready)
        oldSocket.event(.message(welcome))
        oldSocket.event(.closed("late"))
        XCTAssertTrue(socket.messages.isEmpty)
        XCTAssertEqual(socket.cancels, 0)
        try await complete(next, on: socket)
    }

    func testCancelWaitingForWelcomeAfterReady() async throws {
        let wire = Wire(known: true)
        defer { wire.transport.close() }
        let run = wire.pull()
        let socket = try await wire.socketStarted.next()
        socket.event(.ready)
        let hello = try await socket.sent.next()
        XCTAssertEqual(hello.type, "hello")
        run.task.cancel()
        try await assertCancelled(run)
        XCTAssertEqual(socket.cancels, 1)
        socket.event(.message(welcome))
        XCTAssertEqual(socket.messages.map(\.type), ["hello"])
    }

    func testCancelWaitingForLaterPageAndIgnoreOldReplyWithNewRequestID() async throws {
        let wire = Wire(known: true)
        defer { wire.transport.close() }
        let run = wire.pull()
        let oldSocket = try await wire.socketStarted.next()
        let page1 = try await authenticate(oldSocket)
        oldSocket.event(.message(page(page1.id, rev: 1, more: true)))
        let page2 = try await oldSocket.sent.next()
        XCTAssertNotEqual(page1.id, page2.id)
        run.task.cancel()
        try await assertCancelled(run)
        XCTAssertEqual(oldSocket.cancels, 1)

        let next = wire.pull()
        let socket = try await wire.socketStarted.next()
        let request = try await authenticate(socket)
        // Даже валидный тип, свежий id и синтаксически верный ответ не принимаются от прежнего сокета.
        oldSocket.event(.message(page(request.id, rev: 99)))
        oldSocket.event(.closed("late"))
        socket.event(.message(page(request.id, rev: 7)))
        let result = try await next.done.next().get()
        XCTAssertEqual(result, 7)
        XCTAssertEqual(socket.cancels, 0)
        wire.transport.close()
        XCTAssertEqual(socket.cancels, 1)
    }

    func testHandshakeTimeoutClosesSocketAndExplicitCloseStillReturnsClosed() async throws {
        let wire = Wire(known: true)
        defer { wire.transport.close() }
        let run = wire.pull()
        let old = try await wire.socketStarted.next()
        let timer = try await wire.waiting.next()
        XCTAssertEqual(timer.duration, LANSyncTransport.replyTimeout)
        timer.fire()
        guard case let .failure(error) = try await run.done.next() else {
            return XCTFail("No response to hello")
        }
        XCTAssertEqual(error as? RemoteSyncError, .timeout)
        XCTAssertEqual(old.cancels, 1)

        let next = wire.pull()
        let socket = try await wire.socketStarted.next()
        _ = try await authenticate(socket)
        wire.transport.close()
        guard case let .failure(error) = try await next.done.next() else {
            return XCTFail("Explicit close must fail the waiting request")
        }
        XCTAssertEqual(error as? RemoteSyncError, .closed)
        XCTAssertEqual(socket.cancels, 1)
    }

    func testSuccessfulExchangesReuseAuthenticatedSocket() async throws {
        let wire = Wire(known: true)
        defer { wire.transport.close() }
        let first = wire.pull()
        let socket = try await wire.socketStarted.next()
        try await complete(first, on: socket)

        let second = wire.pull()
        let request = try await socket.sent.next()
        XCTAssertEqual(request.type, "sync_pull")
        XCTAssertEqual(wire.sockets.count, 1)
        XCTAssertEqual(socket.messages.map(\.type), ["hello", "sync_pull", "sync_pull"])
        socket.event(.message(page(request.id, rev: 8)))
        let revision = try await second.done.next().get()
        XCTAssertEqual(revision, 8)
    }

    private func assertCancelled(_ run: Run) async throws {
        guard case let .failure(error) = try await run.done.next() else {
            return XCTFail("Expected CancellationError without advancing the clock")
        }
        XCTAssertTrue(error is CancellationError)
    }

    private var welcome: String { #"{"v":1,"type":"welcome","body":{"pc":{"id":"pc","name":"PC"}}}"# }

    private func page(_ id: String, rev: Int, more: Bool = false) -> String {
        #"{"v":1,"type":"sync_pull","re":"\#(id)","body":{"rev":\#(rev),"changes":[],"more":\#(more)}}"#
    }

    private func authenticate(_ socket: Socket) async throws -> Message {
        socket.event(.ready)
        let hello = try await socket.sent.next()
        XCTAssertEqual(hello.type, "hello")
        socket.event(.message(welcome))
        let request = try await socket.sent.next()
        XCTAssertEqual(request.type, "sync_pull")
        return request
    }

    private func complete(_ run: Run, on socket: Socket) async throws {
        let request = try await authenticate(socket)
        socket.event(.message(page(request.id, rev: 5)))
        let revision = try await run.done.next().get()
        XCTAssertEqual(revision, 5)
    }

    // Сигналы управляют порядком событий; реальное время используется только как watchdog при регрессии.
    @MainActor
    private final class Signal<T: Sendable> {
        private enum SignalError: Error { case noEvent, timedOut }
        private let pair = AsyncStream<T>.makeStream()
        func emit(_ value: T) { pair.continuation.yield(value) }
        func next() async throws -> T {
            let stream = pair.stream
            return try await withThrowingTaskGroup(of: T.self) { group in
                group.addTask {
                    var iterator = stream.makeAsyncIterator()
                    guard let event = await iterator.next() else { throw SignalError.noEvent }
                    return event
                }
                group.addTask {
                    try await Task.sleep(for: .seconds(2))
                    throw SignalError.timedOut
                }
                defer { group.cancelAll() }
                guard let first = try await group.next() else { throw SignalError.noEvent }
                return first
            }
        }
    }

    private struct Run {
        let task: Task<Void, Never>
        let done: Signal<Result<Int, Error>>
    }

    private struct Message: Decodable, Sendable {
        let type: String
        let id: String
    }

    @MainActor
    private final class Browser: LANSyncBrowser {
        let onChange: @MainActor ([RemotePC]) -> Void
        let onFail: @MainActor (String) -> Void
        let starts: Signal<Browser>
        private(set) var stops = 0

        init(_ starts: Signal<Browser>, _ onChange: @escaping @MainActor ([RemotePC]) -> Void,
             _ onFail: @escaping @MainActor (String) -> Void) {
            self.starts = starts
            self.onChange = onChange
            self.onFail = onFail
        }

        func start() { starts.emit(self) }
        func stop() { stops += 1 }
    }

    @MainActor
    private final class Socket: LANSyncConnection {
        let event: @MainActor (RemoteConnection.Event) -> Void
        let starts: Signal<Socket>
        let sent = Signal<Message>()
        private(set) var messages: [Message] = []
        private(set) var cancels = 0

        init(_ starts: Signal<Socket>, _ event: @escaping @MainActor (RemoteConnection.Event) -> Void) {
            self.starts = starts
            self.event = event
        }

        func start() { starts.emit(self) }
        func send(_ text: String) {
            guard let message = try? JSONDecoder().decode(Message.self, from: Data(text.utf8)) else {
                return XCTFail("Invalid message envelope")
            }
            messages.append(message)
            sent.emit(message)
        }
        func cancel() { cancels += 1 }
    }

    @MainActor
    private final class Wire {
        struct Timer: Sendable {
            let duration: Duration
            let event: AsyncStream<Void>.Continuation
            func fire() { event.yield(()); event.finish() }
        }

        let pc = RemotePC(id: "pc", name: "PC", endpoint: .host("127.0.0.1", port: 53120))
        let browserStarted = Signal<Browser>()
        let socketStarted = Signal<Socket>()
        let waiting = Signal<Timer>()
        private(set) var browsers: [Browser] = []
        private(set) var sockets: [Socket] = []
        private let known: Bool

        init(known: Bool = false) { self.known = known }

        lazy var transport = makeTransport()

        private func makeTransport() -> LANSyncTransport {
            LANSyncTransport(
                pcID: pc.id, key: "fixture-pairing-key", device: RemoteDevice(id: "phone", name: "Phone"),
                known: known ? pc : nil,
                makeBrowser: { [unowned self] change, fail in
                    let browser = Browser(browserStarted, change, fail)
                    browsers.append(browser)
                    return browser
                }, makeConnection: { [unowned self] _, event in
                    let socket = Socket(socketStarted, event)
                    sockets.append(socket)
                    return socket
                }, sleep: { [waiting] duration in
                    let pair = AsyncStream<Void>.makeStream()
                    waiting.emit(Timer(duration: duration, event: pair.continuation))
                    var iterator = pair.stream.makeAsyncIterator()
                    _ = await iterator.next()
                    try Task.checkCancellation()
                }
            )
        }

        func pull(cancelBeforeStart: Bool = false) -> Run {
            let done = Signal<Result<Int, Error>>()
            let task = Task { [transport] in
                if cancelBeforeStart { withUnsafeCurrentTask { $0?.cancel() } }
                do { done.emit(.success(try await transport.pull(since: 0).rev)) }
                catch { done.emit(.failure(error)) }
            }
            return Run(task: task, done: done)
        }
    }
}
