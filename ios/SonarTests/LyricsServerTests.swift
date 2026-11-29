import XCTest
@testable import Sonar

/// Тексты с сервера (PACK_1 §5) — как ПК `lyrics/server.rs`: свой текст перебивает lrclib, промах уходит серверу
/// без личных данных, без входа сервер не спрашиваем, правила — сначала с сервера.
final class LyricsServerTests: XCTestCase {
    /// Обычный поиск: что вернуть и сколько раз спросили.
    final class Inner: LyricsProviding, @unchecked Sendable {
        let answer: Lyrics?
        private(set) var calls = 0
        init(_ answer: Lyrics?) { self.answer = answer }
        func find(_ query: LyricsQuery) async throws -> Lyrics? {
            calls += 1
            return answer
        }
        func annotations(_ query: LyricsQuery) async throws -> [LyricsAnnotation] { [] }
        func translate(_ lines: [String], to language: String) async throws -> (lines: [String], source: String) { (lines, "ru") }
    }

    static let base = URL(string: "https://try-sonar.ru/api")!
    static let query = LyricsQuery(artist: "kyle", title: "cold room", duration: 120, key: "sc:1")
    static let lrclib = Lyrics(lines: LyricsParser.plainLines("lrclib"), synced: false, source: Lyrics.lrclib)

    private func finder(_ inner: Inner, _ transport: FakeLyricsTransport, signedIn: Bool = true,
                        rules: LyricsRules = LyricsRules(remote: nil)) -> ServerFirstLyrics {
        ServerFirstLyrics(inner: inner, transport: transport, rules: rules,
                          credentials: { signedIn ? (Self.base, "tok") : nil }, health: LyricsServerHealth())
    }

    /// Промах уходит фоном — подождать, пока он дойдёт.
    private func waitForPost(_ transport: FakeLyricsTransport) async {
        for _ in 0..<50 where !transport.requests.contains(where: { $0.httpMethod == "POST" }) {
            try? await Task.sleep(for: .milliseconds(20))
        }
    }

    func testOwnTextBeatsLrclib() async throws {
        let transport = FakeLyricsTransport { _ in json(#"{"ref":"sc:1","synced":true,"text":"[00:01.00]Раз\n[00:03.00]Два","source":"sonar"}"#) }
        let inner = Inner(Self.lrclib)
        let found = try await finder(inner, transport).find(Self.query)
        XCTAssertEqual(found?.source, LyricsServer.source)
        XCTAssertEqual(found?.synced, true)
        XCTAssertEqual(found?.lines.count, 2)
        XCTAssertEqual(inner.calls, 0, "свой текст есть — lrclib не спрашиваем")
        let request = try XCTUnwrap(transport.requests.first)
        XCTAssertEqual(request.url?.path, "/api/lyrics/sc:1")
        XCTAssertEqual(request.value(forHTTPHeaderField: "Authorization"), "Bearer tok")
    }

    func testNoOwnTextFallsBackAndReportsMiss() async throws {
        let transport = FakeLyricsTransport { _ in nil } // 404 на всё
        let found = try await finder(Inner(nil), transport).find(Self.query)
        XCTAssertNil(found)
        await waitForPost(transport)
        let miss = try XCTUnwrap(transport.requests.first { $0.httpMethod == "POST" })
        XCTAssertEqual(miss.url?.path, "/api/lyrics/misses")
        let body = try XCTUnwrap(JSONSerialization.jsonObject(with: miss.httpBody ?? Data()) as? [String: Any])
        let item = try XCTUnwrap((body["misses"] as? [[String: Any]])?.first)
        XCTAssertEqual(Set(item.keys), ["ref", "artist", "title"], "только ссылка, исполнитель и название")

        let found2 = try await finder(Inner(Self.lrclib), FakeLyricsTransport { _ in nil }).find(Self.query)
        XCTAssertEqual(found2?.source, Lyrics.lrclib)
    }

    func testSignedOutAsksNobody() async throws {
        let transport = FakeLyricsTransport { _ in json("{}") }
        let found = try await finder(Inner(nil), transport, signedIn: false).find(Self.query)
        XCTAssertNil(found)
        XCTAssertTrue(transport.requests.isEmpty)
    }

    func testLocalAndInstrumentalAreNotAskedOrReported() async throws {
        let transport = FakeLyricsTransport { _ in nil }
        let local = LyricsQuery(artist: "я", title: "мой файл", duration: 60, key: "local:abc")
        _ = try await finder(Inner(nil), transport).find(local)
        let rules = LyricsRules(remote: nil, rules: LyricsRuleSet.parse(#"{"ignore":["sc:1"]}"#) ?? LyricsRuleSet())
        _ = try await finder(Inner(nil), transport, rules: rules).find(Self.query)
        try? await Task.sleep(for: .milliseconds(200))
        XCTAssertFalse(transport.requests.contains { $0.httpMethod == "POST" }, "инструментал и локальный — не промах")
        XCTAssertFalse(transport.requests.contains { $0.url?.path.contains("local") == true })
    }

    func testNetworkFailurePausesServer() async throws {
        let transport = FakeLyricsTransport { _ in throw URLError(.timedOut) }
        let f = finder(Inner(Self.lrclib), transport)
        _ = try await f.find(Self.query)
        _ = try await f.find(Self.query)
        XCTAssertEqual(transport.requests.count, 1, "после сбоя сервер на паузе")
    }

    func testRecheckOwnPicksUpChangesAndRemoval() async throws {
        let cachedOwn = try XCTUnwrap(LyricsServer.lyrics(from: Data(#"{"synced":false,"text":"старый"}"#.utf8), duration: 0))
        let changed = FakeLyricsTransport { _ in json(#"{"synced":false,"text":"новый"}"#) }
        let fresh = await finder(Inner(nil), changed).recheckOwn(Self.query, cached: cachedOwn)
        XCTAssertEqual(fresh?.lines.first?.text, "новый")
        let same = FakeLyricsTransport { _ in json(#"{"synced":false,"text":"старый"}"#) }
        let unchanged = await finder(Inner(nil), same).recheckOwn(Self.query, cached: cachedOwn)
        XCTAssertNil(unchanged)
        let removed = await finder(Inner(Self.lrclib), FakeLyricsTransport { _ in nil }).recheckOwn(Self.query, cached: cachedOwn)
        XCTAssertEqual(removed?.source, Lyrics.lrclib, "свой сняли — обычный поиск")
        let keep = await finder(Inner(nil), FakeLyricsTransport { _ in nil }).recheckOwn(Self.query, cached: Self.lrclib)
        XCTAssertNil(keep, "своего нет и не было — кэш как есть")
    }

    func testAnswerParsing() {
        XCTAssertNil(LyricsServer.lyrics(from: Data(#"{"text":"   "}"#.utf8), duration: 0))
        XCTAssertNil(LyricsServer.lyrics(from: Data("not json".utf8), duration: 0))
        let plain = LyricsServer.lyrics(from: Data(#"{"synced":false,"text":"Раз\n\nДва"}"#.utf8), duration: 0)
        XCTAssertEqual(plain?.synced, false)
        XCTAssertEqual(plain?.lines.map(\.text), ["Раз", "", "Два"])
    }

    func testRulesComeFromServerFirst() async {
        let remote = URL(string: "https://example.invalid/lyrics-rules.json")!
        let transport = FakeLyricsTransport { request in
            request.url?.host == "try-sonar.ru" ? json(#"{"reuploaders":["juchen"]}"#) : json(#"{"reuploaders":[]}"#)
        }
        let rules = LyricsRules(remote: remote)
        await rules.use(server: Self.base)
        await rules.refreshIfDue(transport: transport)
        let current = await rules.current
        XCTAssertTrue(current.isReuploader("juchen"))
        XCTAssertEqual(transport.hosts, ["try-sonar.ru"])

        let down = FakeLyricsTransport { request in
            request.url?.host == "try-sonar.ru" ? json("", status: 503) : json(#"{"reuploaders":["bato"]}"#)
        }
        let other = LyricsRules(remote: remote)
        await other.use(server: Self.base)
        await other.refreshIfDue(transport: down)
        let fallback = await other.current
        XCTAssertTrue(fallback.isReuploader("bato"), "сервер не ответил — файл")
    }
}
