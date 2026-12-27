import Foundation
import XCTest
@testable import Sonar

/// «Сейчас играет» на сервер — те же случаи, что в `now_push.rs` ПК.
final class NowPushTests: XCTestCase {
    private func track(_ ref: String) -> Track {
        Track(ref: ref, title: "Song \(ref)", artist: "A", artists: [], album: nil, durationMs: 200_000,
              coverURL: "https://c/\(ref).jpg", url: nil, explicit: false, available: true, plays: nil, tags: nil)
    }

    private func snap(_ count: Int, pos: Int) -> PlaybackSnapshot {
        PlaybackSnapshot(tracks: (0 ..< count).map { track("sc:\($0)") }, order: Array(0 ..< count), pos: pos,
                         position: 12.5, context: "Любимые", shuffle: false, repeatMode: .all, autoRefs: [])
    }

    private let now = Date(timeIntervalSince1970: 1_800_000_000)

    func testCurrentTrackGoesWithMeta() throws {
        let state = NowPush.state(snap(3, pos: 1), isPlaying: true, deviceId: "d1", now: now)
        XCTAssertEqual(state.ref, "sc:1")
        XCTAssertEqual(state.positionMs, 12_500)
        XCTAssertEqual(state.queue, ["sc:0", "sc:1", "sc:2"])
        XCTAssertEqual(state.queueIndex, 1)
        XCTAssertEqual(state.track, .init(title: "Song sc:1", artist: "A", coverURL: "https://c/sc:1.jpg", durationMs: 200_000))
        let json = try JSONValue(data: APIClient.encoder.encode(state))
        guard case let .object(o) = json else { return XCTFail("не объект") }
        XCTAssertEqual(o["repeat"], .string("all"))
        XCTAssertEqual(o["client_ts"], .int(1_800_000_000_000))
        XCTAssertNotNil(o["track"])
    }

    func testUnknownLengthComesFromPlayerOrIsOmitted() throws {
        var bare = track("sc:1")
        bare.durationMs = 0
        bare.coverURL = ""
        XCTAssertEqual(NowPush.meta(bare, playerDurationMs: 93_000).durationMs, 93_000, "длину знает плеер")
        let none = NowPush.meta(bare, playerDurationMs: 0)
        XCTAssertNil(none.durationMs)
        XCTAssertNil(none.coverURL)
        guard case let .object(o) = try JSONValue(data: APIClient.encoder.encode(none)) else { return XCTFail("не объект") }
        XCTAssertNil(o["duration_ms"], "не знаем — не шлём ноль")
        XCTAssertNil(o["cover_url"])
        XCTAssertEqual(NowPush.meta(track("sc:2"), playerDurationMs: 1).durationMs, 200_000, "своя длина важнее плеера")
    }

    func testAlbumGoesWithMetaWhenKnown() throws {
        var t = track("sc:2")
        t.album = nil
        XCTAssertNil(NowPush.meta(t, playerDurationMs: 0).album)
        t.album = AlbumRef(ref: "scalb:7", title: "дом")
        let meta = NowPush.meta(t, playerDurationMs: 0)
        guard case let .object(o) = try JSONValue(data: APIClient.encoder.encode(meta)),
              case let .object(a)? = o["album"] else { return XCTFail("нет альбома") }
        XCTAssertEqual(a["ref"], .string("scalb:7"))
        XCTAssertEqual(a["title"], .string("дом"))
        t.album = AlbumRef(ref: "scalb:7", title: " ")
        XCTAssertNil(NowPush.meta(t, playerDurationMs: 0).album, "без названия не шлём")
    }

    func testTrackUrlGoesOnlyWhenHttps() throws {
        var t = track("sc:5")
        XCTAssertNil(NowPush.meta(t, playerDurationMs: 0).url, "ссылки нет — из id не собираем")
        t.url = "https://soundcloud.com/a/b"
        let meta = NowPush.meta(t, playerDurationMs: 0)
        XCTAssertEqual(meta.url, "https://soundcloud.com/a/b")
        guard case let .object(o) = try JSONValue(data: APIClient.encoder.encode(meta)) else { return XCTFail("не объект") }
        XCTAssertEqual(o["url"], .string("https://soundcloud.com/a/b"))
        t.url = "http://soundcloud.com/a/b"
        XCTAssertNil(NowPush.meta(t, playerDurationMs: 0).url, "http не проходит")
        t.url = "javascript:alert(1)"
        XCTAssertNil(NowPush.meta(t, playerDurationMs: 0).url)
        t.url = ""
        XCTAssertNil(NowPush.meta(t, playerDurationMs: 0).url)
        guard case let .object(none) = try JSONValue(data: APIClient.encoder.encode(NowPush.meta(t, playerDurationMs: 0))) else {
            return XCTFail("не объект")
        }
        XCTAssertNil(none["url"], "нет ссылки — ключа нет вовсе")
    }

    func testPlayedOnlyWithReplacement() throws {
        let plain = NowPush.state(snap(2, pos: 0), isPlaying: true, deviceId: "d1", now: now)
        XCTAssertNil(plain.played, "без замены played не шлём")
        guard case let .object(plainBody) = try JSONValue(data: APIClient.encoder.encode(plain)) else { return XCTFail("не объект") }
        XCTAssertNil(plainBody["played"])

        let routed = NowPush.state(snap(2, pos: 0), isPlaying: true, deviceId: "d1", now: now,
                                   playedAlias: (ref: "ym:77", url: "https://music.yandex.ru/album/5/track/77"))
        XCTAssertEqual(routed.played, .init(source: "ym", url: "https://music.yandex.ru/album/5/track/77"))
        XCTAssertEqual(routed.ref, "sc:0", "ref выбранного трека не меняется")
        guard case let .object(o) = try JSONValue(data: APIClient.encoder.encode(routed)),
              case let .object(p)? = o["played"] else { return XCTFail("нет played") }
        XCTAssertEqual(p["source"], .string("ym"))
        XCTAssertEqual(p["url"], .string("https://music.yandex.ru/album/5/track/77"))
    }

    func testPlayedWithoutKnownUrlHasOnlySource() throws {
        XCTAssertEqual(NowPush.played(aliasRef: "yt:abcdefghijk", url: nil), .init(source: "yt"))
        XCTAssertEqual(NowPush.played(aliasRef: "yt:abcdefghijk", url: "http://youtu.be/x"), .init(source: "yt"), "http не проходит")
        guard case let .object(p) = try JSONValue(data: APIClient.encoder.encode(NowPush.Played(source: "sc"))) else {
            return XCTFail("не объект")
        }
        XCTAssertNil(p["url"])
        XCTAssertNil(NowPush.played(aliasRef: "мусор", url: nil))
        XCTAssertNil(NowPush.played(aliasRef: "scalb:7", url: nil), "не трек — не играет")
    }

    func testLongQueueIsCutAroundCurrent() {
        let state = NowPush.state(snap(500, pos: 300), isPlaying: false, deviceId: "d1", now: now)
        XCTAssertEqual(state.queue.count, NowPush.queueMax)
        XCTAssertEqual(state.queue.first, "sc:250")
        XCTAssertEqual(state.queueIndex, NowPush.queueBefore)
        XCTAssertEqual(state.queue[state.queueIndex!], "sc:300")
        XCTAssertEqual(state.queueTotal, 500)
    }

    func testNothingPlayingIsStopped() {
        let state = NowPush.state(nil, isPlaying: true, deviceId: "d1", now: now)
        XCTAssertNil(state.ref)
        XCTAssertFalse(state.isPlaying)
        XCTAssertNil(state.track)
    }

    func testPusherSendsPut() async {
        let api = FakeAPI()
        api.on("PUT /player/state", 204, "")
        let client = APIClient(base: URL(string: "https://try-sonar.ru/api")!, token: "tok", fetch: api.fetch)
        let state = NowPush.state(snap(2, pos: 0), isPlaying: true, deviceId: "d1", now: now)

        await NowPusher().submit(state, client: client)

        XCTAssertEqual(api.count("PUT /player/state"), 1)
        guard case let .object(o)? = api.body("PUT /player/state") else { return XCTFail("нет тела") }
        XCTAssertEqual(o["ref"], .string("sc:0"))
        XCTAssertEqual(o["device_id"], .string("d1"))
    }

    private actor StreamAPI {
        struct Call: Sendable {
            let path: String
            let generation: String?
            let sequence: String?
            let body: Data?
        }

        var calls: [Call] = []
        var openFailures: Int
        var putFailures: Int
        let probeStatus: Int
        let orderedStatus: Int

        init(probeStatus: Int = 200, orderedStatus: Int = 204, openFailures: Int = 0, putFailures: Int = 0) {
            self.probeStatus = probeStatus
            self.orderedStatus = orderedStatus
            self.openFailures = openFailures
            self.putFailures = putFailures
        }

        func fetch(_ request: URLRequest) -> (Data, Int) {
            let path = "\(request.httpMethod ?? "") \(request.url?.path ?? "")"
            calls.append(Call(path: path, generation: request.value(forHTTPHeaderField: "X-Sonar-Player-Generation"),
                              sequence: request.value(forHTTPHeaderField: "X-Sonar-Player-Seq"), body: request.httpBody))
            switch path {
            case "GET /api/player/stream":
                return (Data(#"{"generation":0}"#.utf8), probeStatus)
            case "POST /api/player/stream":
                if openFailures > 0 { openFailures -= 1; return (Data(), 502) }
                return (Data(#"{"generation":1}"#.utf8), 200)
            case "PUT /api/player/stream/state":
                if putFailures > 0 { putFailures -= 1; return (Data(), 502) }
                return (Data(#"{"error":{"code":"player_stream_conflict","message":"Поток сменился"}}"#.utf8), orderedStatus)
            case "PUT /api/player/state": return (Data(), 204)
            default: return (Data(), 500)
            }
        }
    }

    private func streamClient(_ server: StreamAPI) -> APIClient {
        APIClient(base: URL(string: "https://sonar.example/api")!, token: "fake", fetch: { await server.fetch($0) })
    }

    func testOrderedPusherDoesNotSubmitOlderCaptureEvenIfItsTaskArrivesLater() async throws {
        let server = StreamAPI()
        let sender = pusher(Recorder(failLeft: 0))
        let client = streamClient(server)
        let first = state(1)
        await sender.submit(first, client: client, captureSequence: 2)
        await sender.submit(state(0), client: client, captureSequence: 1)
        var seek = first
        seek.positionMs = 10
        seek.clientTs -= 10000  // перевели часы назад: новый capture всё равно должен уйти
        await sender.submit(seek, client: client, captureSequence: 3)

        let calls = await server.calls
        XCTAssertEqual(calls.map(\.path), ["GET /api/player/stream", "POST /api/player/stream",
                                         "PUT /api/player/stream/state", "PUT /api/player/stream/state"])
        XCTAssertEqual(calls.compactMap(\.sequence), ["2", "3"])
        XCTAssertEqual(calls.compactMap(\.generation), ["1", "1"])
        let payload = try XCTUnwrap(calls.last?.body)
        guard case let .object(body) = try JSONValue(data: payload) else { return XCTFail("нет снимка") }
        XCTAssertEqual(body["position_ms"], .int(10))
        XCTAssertNil(body["generation"])
    }

    func testOrderedHandshakeAndSnapshotRetriesKeepTheSameIdentity() async {
        let server = StreamAPI(openFailures: 1, putFailures: 1)
        let sender = pusher(Recorder(failLeft: 0))
        await sender.submit(state(0), client: streamClient(server), captureSequence: 8)
        await waitFor { await server.calls.filter { $0.sequence == "8" }.count == 2 }

        let calls = await server.calls
        let opens = calls.filter { $0.path == "POST /api/player/stream" }
        let sends = calls.filter { $0.sequence != nil }
        XCTAssertEqual(calls.filter { $0.path == "GET /api/player/stream" }.count, 1)
        XCTAssertEqual(opens.count, 2)
        XCTAssertEqual(opens.first?.body, opens.last?.body)
        XCTAssertEqual(sends.compactMap(\.sequence), ["8", "8"])
        XCTAssertEqual(sends.compactMap(\.generation), ["1", "1"])
        XCTAssertEqual(sends.first?.body, sends.last?.body)
    }

    func testPrivateSessionDropsRetryAndLateCaptureWithoutLosingNextPublicTrack() async {
        let server = StreamAPI(putFailures: 1)
        let sender = pusher(Recorder(failLeft: 0), sleep: { _ in try await Task.sleep(for: .seconds(60)) })
        let client = streamClient(server)
        await sender.submit(state(0), client: client, captureSequence: 1)
        let before = await sender.isRetrying
        XCTAssertTrue(before)
        await sender.cancelPending(through: 3)
        let retrying = await sender.isRetrying
        XCTAssertFalse(retrying)
        await sender.submit(state(1), client: client, captureSequence: 2)
        await sender.submit(state(2), client: client, captureSequence: 4)
        await sender.cancelPending(through: 3)
        let calls = await server.calls
        XCTAssertEqual(calls.compactMap(\.sequence), ["1", "4"])
    }

    func testOrderedProbeAllowsOldServerButStreamConflictDoesNotDowngrade() async {
        let old = StreamAPI(probeStatus: 404)
        let oldSender = pusher(Recorder(failLeft: 0))
        await oldSender.submit(state(0), client: streamClient(old), captureSequence: 1)
        let oldCalls = await old.calls
        XCTAssertEqual(oldCalls.map(\.path), ["GET /api/player/stream", "PUT /api/player/state"])

        let replaced = StreamAPI(orderedStatus: 409)
        let newSender = pusher(Recorder(failLeft: 0))
        let client = streamClient(replaced)
        await newSender.submit(state(0), client: client, captureSequence: 1)
        await newSender.submit(state(1), client: client, captureSequence: 2)
        let replacedCalls = await replaced.calls
        XCTAssertEqual(replacedCalls.map(\.path), ["GET /api/player/stream", "POST /api/player/stream", "PUT /api/player/stream/state"])
    }

    // MARK: - Повторы (IOS_COMPACT Б2)

    private actor Recorder {
        var sent: [String?] = []
        var delays: [Double] = []
        var failLeft: Int
        init(failLeft: Int) { self.failLeft = failLeft }
        func send(_ state: NowPush.State) throws {
            sent.append(state.ref)
            if failLeft > 0 {
                failLeft -= 1
                throw APIError(status: 0, code: "network", message: "нет связи", detail: "таймаут, -1001")
            }
        }
        func slept(_ seconds: Double) { delays.append(seconds) }
        func setFail(_ n: Int) { failLeft = n }
    }

    private func state(_ pos: Int) -> NowPush.State {
        NowPush.state(snap(3, pos: pos), isPlaying: false, deviceId: "d1", now: now)
    }

    private func pusher(_ rec: Recorder, sleep: NowPusher.Sleep? = nil, offline: Bool = false,
                        clock: Date = Date(timeIntervalSince1970: 1_800_000_000)) -> NowPusher {
        NowPusher(sleep: sleep ?? { seconds in await rec.slept(seconds) },
                  hold: { { } }, clock: { clock }, publish: { _ in }, offline: { offline })
    }

    /// Ждать, пока условие не станет истинным (повтор идёт в своей задаче).
    private func waitFor(_ check: @escaping () async -> Bool) async {
        for _ in 0 ..< 200 {
            if await check() { return }
            try? await Task.sleep(nanoseconds: 10_000_000)
        }
        XCTFail("не дождались")
    }

    func testFailedPushRetriesWithBackoffUntilSent() async {
        let rec = Recorder(failLeft: 3)
        let pusher = pusher(rec)
        await pusher.submit(state(1)) { try await rec.send($0) }
        await waitFor { await rec.sent.count == 4 }
        let delays = await rec.delays
        XCTAssertEqual(delays, [5, 15, 30])
        let sent = await rec.sent
        XCTAssertEqual(sent, ["sc:1", "sc:1", "sc:1", "sc:1"], "повтор — то же состояние")
        let status = await pusher.status
        XCTAssertEqual(status.failures, 0)
        XCTAssertNotNil(status.lastOK)
        XCTAssertEqual(status.lastError, "таймаут, -1001", "последняя ошибка остаётся видна")
        let retrying = await pusher.isRetrying
        XCTAssertFalse(retrying)
    }

    func testNewStateDuringRetryReplacesOldAndGoesAtOnce() async {
        let rec = Recorder(failLeft: 1)
        // повтор «ждёт» до отмены — новое состояние должно уйти, не дожидаясь его
        let pusher = pusher(rec, sleep: { _ in try await Task.sleep(nanoseconds: 60_000_000_000) })
        await pusher.submit(state(0)) { try await rec.send($0) }
        let retrying = await pusher.isRetrying
        XCTAssertTrue(retrying)
        await pusher.submit(state(2)) { try await rec.send($0) }
        let sent = await rec.sent
        XCTAssertEqual(sent, ["sc:0", "sc:2"], "старое не повторяется, новое ушло сразу")
        let still = await pusher.isRetrying
        XCTAssertFalse(still)
    }

    func testUnauthorizedIsNotRetried() async {
        let rec = Recorder(failLeft: 0)
        let pusher = pusher(rec)
        await pusher.submit(state(0)) { _ in throw APIError(status: 401, code: "unauthorized", message: "нет") }
        let retrying = await pusher.isRetrying
        XCTAssertFalse(retrying)
        let status = await pusher.status
        XCTAssertEqual(status.lastError, "HTTP 401")
        XCTAssertTrue(NowPusher.retryable(APIError(status: 429, code: "http_429", message: "")))
        XCTAssertTrue(NowPusher.retryable(APIError(status: 502, code: "http_502", message: "")))
        XCTAssertFalse(NowPusher.retryable(APIError(status: 400, code: "bad", message: "")))
    }

    func testBackoffStopsGrowingAtSixtySeconds() async {
        let rec = Recorder(failLeft: 6)
        let pusher = pusher(rec)
        await pusher.submit(state(1)) { try await rec.send($0) }
        await waitFor { await rec.sent.count == 7 }
        let delays = await rec.delays
        XCTAssertEqual(delays, [5, 15, 30, 60, 60, 60])
    }

    func testOfflineAndStaleStatesAreNotRetried() async {
        let rec = Recorder(failLeft: 5)
        let off = pusher(rec, offline: true)
        await off.submit(state(0)) { try await rec.send($0) }
        let offRetrying = await off.isRetrying
        XCTAssertFalse(offRetrying, "в офлайне — без повторов")
        // снимок сделан 10 минут назад (часы ушли вперёд) — старое не повторяем
        let late = pusher(rec, clock: Date(timeIntervalSince1970: 1_800_000_600))
        await late.submit(state(1)) { try await rec.send($0) }
        let lateRetrying = await late.isRetrying
        XCTAssertFalse(lateRetrying, "старое состояние перетёрло бы живое с другого устройства")
    }
}
