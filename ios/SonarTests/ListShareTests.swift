import XCTest
@testable import Sonar

// Ссылки на плейлист и альбом (docs/PACK_2.md §7) — порт `windows/src/lib/list-share.test.ts`, правила менять в обоих
// местах. Общий пример — `site/src/lib/list-share.fixture.json`: тело запроса, ссылки и снимки сходятся с ПК.

final class ListShareTests: XCTestCase {
    private func fixture() throws -> JSONValue {
        let url = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("site/src/lib/list-share.fixture.json")
        try XCTSkipUnless(FileManager.default.fileExists(atPath: url.path), "нет общего примера рядом с тестами")
        return try JSONValue(data: Data(contentsOf: url))
    }

    func testBodyMatchesPC() throws {
        for c in try fixture()["body"].items {
            let items = c["tracks"].items.map {
                ListShare.item(ref: $0["ref"].string, title: $0["title"].string, artist: $0["artist"].string,
                               durationMs: $0["duration_ms"].number, cover: $0["cover_url"].string)
            }
            let got = ListShare.body(kind: c["kind"].string ?? "", name: c["title"].string ?? "", items: items,
                                     artist: c["artist"].string, cover: c["cover"].string,
                                     playlistID: c["playlist_id"].string)
            let want: JSONValue? = c["expect"] == .null ? nil : c["expect"]
            XCTAssertEqual(got, want, c["name"].string ?? "")
        }
    }

    func testLinksMatchPC() throws {
        for c in try fixture()["links"].items {
            XCTAssertEqual(ListShare.code(from: c["input"].string ?? ""), c["code"].string, c["input"].string ?? "")
        }
    }

    func testUrlsMatchPC() throws {
        for c in try fixture()["urls"].items {
            let url = ListShare.url(code: c["code"].string ?? "", lang: c["lang"].string ?? "ru")
            XCTAssertEqual(url?.absoluteString, c["url"].string)
        }
    }

    func testSnapshotsMatchPC() throws {
        for c in try fixture()["snapshots"].items {
            let got = ListShare.snapshot(c["raw"]).map(ListShare.json)
            let want: JSONValue? = c["expect"] == .null ? nil : c["expect"]
            XCTAssertEqual(got, want, c["name"].string ?? "")
        }
    }

    func testTotalOnlyWhenCut() {
        let items = (1...201).map { ListShare.item(ref: "ym:\($0)", title: "Т\($0)", artist: "", durationMs: nil, cover: nil) }
        let body = ListShare.body(kind: "playlist", name: "Много", items: items)
        XCTAssertEqual(body?["total"].int, 201)
        XCTAssertEqual(body?["tracks"].items.count, 200)
        XCTAssertNil(ListShare.body(kind: "playlist", name: "Мало", items: Array(items.prefix(3)))?["total"].int)
    }

    func testLiveSource() {
        XCTAssertEqual(ListShare.liveSource("pl_01HXYZ-abc"), "pl:pl_01HXYZ-abc")
        XCTAssertEqual(ListShare.liveSource("a:b_c-D9"), "pl:a:b_c-D9")
        XCTAssertNil(ListShare.liveSource(nil))
        XCTAssertNil(ListShare.liveSource(""))
        XCTAssertNil(ListShare.liveSource("pl 1/.."))
        XCTAssertNil(ListShare.liveSource("плейлист"))
        // `pl:` + id — не длиннее 80: 77 знаков id ещё можно, 78 — уже нет
        XCTAssertEqual(ListShare.liveSource(String(repeating: "a", count: 77)), "pl:" + String(repeating: "a", count: 77))
        XCTAssertNil(ListShare.liveSource(String(repeating: "a", count: 78)))
    }

    func testBodySourceOnlyForPlaylist() {
        let items = [ListShare.item(ref: "sc:42", title: "Песня", artist: "Группа", durationMs: nil, cover: nil)]
        XCTAssertEqual(ListShare.body(kind: "playlist", name: "Мой", items: items, playlistID: "pl_1")?["source"].string, "pl:pl_1")
        XCTAssertNil(ListShare.body(kind: "album", name: "Альбом", items: items, playlistID: "pl_1")?["source"].string)
        XCTAssertNil(ListShare.body(kind: "playlist", name: "Мой", items: items, playlistID: "pl 1")?["source"].string)
        XCTAssertNil(ListShare.body(kind: "playlist", name: "Мой", items: items)?["source"].string)
    }

    func testPlaylistIDOfSource() {
        XCTAssertEqual(ListShare.playlistID(ofSource: "pl:pl_1"), "pl_1")
        XCTAssertNil(ListShare.playlistID(ofSource: "pl:"))
        XCTAssertNil(ListShare.playlistID(ofSource: "x:pl_1"))
        XCTAssertNil(ListShare.playlistID(ofSource: nil))
    }

    func testSharedSetRoundTrip() {
        XCTAssertEqual(ListShare.parseShared(nil), [])
        XCTAssertEqual(ListShare.parseShared("мусор"), [])
        XCTAssertEqual(ListShare.parseShared("{\"a\":1}"), [])
        XCTAssertEqual(ListShare.parseShared("[\"a\",1,\"b\",\"a\"]"), ["a", "b"])
        let many = (1...600).map { "pl_\($0)" }
        let kept = ListShare.parseShared(ListShare.encodeShared(many))
        XCTAssertEqual(kept.count, 500)
        XCTAssertEqual(kept.first, "pl_101")
        XCTAssertEqual(kept.last, "pl_600")
    }

    @MainActor
    func testLiveRememberAndForget() throws {
        let suite = "ListShareLiveTests"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defaults.removePersistentDomain(forName: suite)
        defer { defaults.removePersistentDomain(forName: suite) }
        let live = ListShareLive(defaults: defaults)
        live.remember(source: "pl:pl_1")
        live.remember(source: "pl:pl_1")
        live.remember(source: nil)
        XCTAssertTrue(live.isShared("pl_1"))
        XCTAssertEqual(ListShare.parseShared(defaults.string(forKey: ListShareLive.storageKey)), ["pl_1"])
        XCTAssertTrue(ListShareLive(defaults: defaults).isShared("pl_1"))
        live.forget("pl_1")
        XCTAssertFalse(live.isShared("pl_1"))
        XCTAssertEqual(ListShare.parseShared(defaults.string(forKey: ListShareLive.storageKey)), [])
    }

    @MainActor
    func testLiveClearWipesDefaultsAndIds() throws {
        let suite = "ListShareLiveClearTests"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defaults.removePersistentDomain(forName: suite)
        defer { defaults.removePersistentDomain(forName: suite) }
        let live = ListShareLive(defaults: defaults)
        live.remember(source: "pl:pl_1")
        live.remember(source: "pl:pl_2")
        XCTAssertNotNil(defaults.string(forKey: ListShareLive.storageKey))
        live.clear()
        XCTAssertFalse(live.isShared("pl_1"))
        XCTAssertFalse(live.isShared("pl_2"))
        XCTAssertNil(defaults.object(forKey: ListShareLive.storageKey))
        XCTAssertFalse(ListShareLive(defaults: defaults).isShared("pl_1"))
        // после очистки снова можно запоминать
        live.remember(source: "pl:pl_3")
        XCTAssertTrue(live.isShared("pl_3"))
        // очередь пуста — сброс ничего не делает и не падает
        live.flushPending()
    }

    /// Плейлист удалён на другом устройстве (синк `remove`) — живая ссылка про него забывается.
    @MainActor
    func testSyncedRemoveForgetsSharedPlaylist() {
        let store = guestPlaylistStore(file: tempDirectory().appendingPathComponent("collections.json"))
        let playlist = SonarPlaylist(id: "pl_live_forget", name: "Тест", tracks: [], hidden: false, sourceRef: nil,
                                     createdAt: 1, updatedAt: 1)
        store.applySynced(upsert: [playlist])
        ListShareLive.shared.remember(source: "pl:pl_live_forget")
        defer { ListShareLive.shared.forget("pl_live_forget") }
        XCTAssertTrue(ListShareLive.shared.isShared("pl_live_forget"))
        store.applySynced(upsert: [], remove: ["pl_live_forget"])
        XCTAssertFalse(ListShareLive.shared.isShared("pl_live_forget"))
        XCTAssertNil(store.playlist("pl_live_forget"))
    }

    func testSnapshotTracksPlayable() throws {
        let snap = try XCTUnwrap(ListShare.snapshot(.object([
            "kind": .string("album"), "name": .string("А"),
            "tracks": .array([.object(["ref": .string("sc:5"), "title": .string("Т"), "artist": .string("Кто")])]),
        ])))
        let t = try XCTUnwrap(ListShare.tracks(snap).first)
        XCTAssertEqual(t.ref, "sc:5")
        XCTAssertEqual(t.durationMs, 0)
        XCTAssertTrue(t.available)
        XCTAssertEqual(ListShare.source("Ab3xY9z"), "sonar:p/Ab3xY9z")
    }
}

// «Поделиться» плейлистом без долгого ожидания (OWNER_TASK Э4): кэш кода, порог первого тапа, fallback, поздний ответ.

@MainActor
final class ListShareFlowTests: XCTestCase {
    private let suite = "ListShareFlowTests"
    private var defaults: UserDefaults!
    private var cache: ListCodeCache!

    override func setUp() async throws {
        defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defaults.removePersistentDomain(forName: suite)
        cache = ListCodeCache(defaults: defaults)
        ListShareFlow.forgetInflight()
    }

    override func tearDown() async throws {
        defaults.removePersistentDomain(forName: suite)
        ListShareFlow.forgetInflight()
    }

    private final class Probe {
        var fetches = 0
        var remembered = 0
        var resendFailed: [String] = []
    }

    /// Запрос «на сервере»: висит, пока тест сам не отпустит, — часы в тестах не участвуют.
    @MainActor
    private final class Latch {
        private var waiters: [CheckedContinuation<Void, Never>] = []
        private var isOpen = false

        func wait() async {
            if isOpen { return }
            await withCheckedContinuation { waiters.append($0) }
        }

        func open() {
            isOpen = true
            let all = waiters
            waiters = []
            for waiter in all { waiter.resume() }
        }
    }

    private func body(_ name: String = "Мой", playlistID: String? = nil, ref: String = "sc:42") -> JSONValue {
        let items = [ListShare.item(ref: ref, title: "Песня", artist: "Группа", durationMs: nil, cover: nil)]
        return ListShare.body(kind: "playlist", name: name, items: items, playlistID: playlistID) ?? .null
    }

    private func waitFor(_ condition: @MainActor () -> Bool) async {
        for _ in 0..<200 where !condition() { try? await Task.sleep(for: .milliseconds(10)) }
    }

    private func share(
        _ body: JSONValue, user: String? = "u1", current: String? = "u1", wait: Duration = .seconds(5), probe: Probe,
        fetch: @escaping @MainActor () async -> ListShareFlow.Fetched
    ) async -> ListShareOutcome {
        await ListShareFlow.share(
            body: body, userId: user, cache: cache, wait: wait, currentUserId: { current },
            fetch: { probe.fetches += 1; return await fetch() },
            onCode: { probe.remembered += 1 },
            onLiveResendFailed: { probe.resendFailed.append($0) })
    }

    // MARK: ключ кэша

    func testKeyLiveListIgnoresBodyChanges() {
        let a = ListCodeCache.key(userId: "u1", body: body("Мой", playlistID: "pl_1"))
        let b = ListCodeCache.key(userId: "u1", body: body("Переименован", playlistID: "pl_1", ref: "sc:99"))
        XCTAssertEqual(a, b)
        XCTAssertEqual(a, "u1:pl:pl_1")
        XCTAssertNotEqual(a, ListCodeCache.key(userId: "u1", body: body("Мой", playlistID: "pl_2")))
    }

    func testKeySnapshotFollowsBody() {
        let a = ListCodeCache.key(userId: "u1", body: body("Альбом"))
        XCTAssertEqual(a, ListCodeCache.key(userId: "u1", body: body("Альбом")))
        XCTAssertNotEqual(a, ListCodeCache.key(userId: "u1", body: body("Альбом 2")))
        XCTAssertNotEqual(a, ListCodeCache.key(userId: "u1", body: body("Альбом", ref: "sc:43")))
        XCTAssertTrue(a.hasPrefix("u1:h:"))
        XCTAssertEqual(ListCodeCache.digest(body("Альбом")).count, 64)
    }

    func testKeyOtherUserMisses() {
        let live = body("Мой", playlistID: "pl_1")
        cache.store("AbC1234", for: ListCodeCache.key(userId: "u1", body: live))
        XCTAssertEqual(cache.code(for: ListCodeCache.key(userId: "u1", body: live)), "AbC1234")
        XCTAssertNil(cache.code(for: ListCodeCache.key(userId: "u2", body: live)))
    }

    // MARK: кэш

    func testCachePersistsAndClears() {
        cache.store("AbC1234", for: "u1:pl:pl_1")
        cache.store("bad", for: "u1:pl:pl_2")
        XCTAssertNil(cache.code(for: "u1:pl:pl_2"), "невалидный код не кладём")
        XCTAssertEqual(ListCodeCache(defaults: defaults).code(for: "u1:pl:pl_1"), "AbC1234")
        cache.clear()
        XCTAssertNil(cache.code(for: "u1:pl:pl_1"))
        XCTAssertNil(defaults.object(forKey: ListCodeCache.storageKey))
        XCTAssertNil(ListCodeCache(defaults: defaults).code(for: "u1:pl:pl_1"))
    }

    func testCacheKeepsNewestWithinLimit() {
        for i in 0..<(ListCodeCache.limit + 5) { cache.store("AbC\(1000 + i)", for: "k\(i)") }
        XCTAssertNil(cache.code(for: "k0"))
        XCTAssertEqual(cache.code(for: "k\(ListCodeCache.limit + 4)"), "AbC\(1000 + ListCodeCache.limit + 4)")
        cache.store("Zzz9999", for: "k10")
        XCTAssertEqual(cache.code(for: "k10"), "Zzz9999")
    }

    func testSignOutClearsSharedCache() {
        ListCodeCache.shared.store("AbC1234", for: "u1:pl:pl_signout")
        ShareLinkClient.clearCodes()
        XCTAssertNil(ListCodeCache.shared.code(for: "u1:pl:pl_signout"))
    }

    // MARK: первый и повторный тап

    func testFirstTapInTimeIsReadyAndCached() async {
        let probe = Probe()
        let list = body("Первый", playlistID: "pl_a")
        let out = await share(list, probe: probe) { .success("AbC1234") }
        XCTAssertEqual(out, .ready(code: "AbC1234", cached: false))
        XCTAssertEqual(cache.code(for: ListCodeCache.key(userId: "u1", body: list)), "AbC1234")
        XCTAssertEqual(probe.remembered, 1)
    }

    func testSecondTapOfSnapshotNeedsNoNetwork() async {
        let probe = Probe()
        let list = body("Альбом")
        _ = await share(list, probe: probe) { .success("AbC1234") }
        let again = await share(list, probe: probe) { .failure(.offline) }
        XCTAssertEqual(again, .ready(code: "AbC1234", cached: true))
        XCTAssertEqual(probe.fetches, 1, "снимок не менялся — сервер второй раз не зовём")
    }

    func testSecondTapOfLiveListIsInstantAndResendsInBackground() async {
        let probe = Probe()
        let list = body("Мой", playlistID: "pl_b")
        cache.store("AbC1234", for: ListCodeCache.key(userId: "u1", body: list))
        let server = Latch()
        let out = await share(list, probe: probe) {
            await server.wait()
            return .success("AbC1234")
        }
        XCTAssertEqual(out, .ready(code: "AbC1234", cached: true), "ответ сервера не ждём")
        await waitFor { probe.fetches == 1 }
        XCTAssertEqual(probe.fetches, 1, "тело живого списка уходит в фоне")
        XCTAssertEqual(probe.remembered, 0)
        server.open()
        await ListShareFlow.settled()
        XCTAssertEqual(probe.remembered, 1)
        XCTAssertTrue(probe.resendFailed.isEmpty)
    }

    func testLiveBackgroundResendFailureQueuesResendLater() async {
        let probe = Probe()
        let list = body("Мой", playlistID: "pl_g")
        cache.store("AbC1234", for: ListCodeCache.key(userId: "u1", body: list))
        let out = await share(list, probe: probe) { .failure(.offline) }
        XCTAssertEqual(out, .ready(code: "AbC1234", cached: true))
        await waitFor { !probe.resendFailed.isEmpty }
        XCTAssertEqual(probe.resendFailed, ["pl_g"], "не дошло — состав досылает ListShareLive")
        XCTAssertEqual(probe.remembered, 0)
    }

    func testChangedLiveListDuringInflightStartsNewRequest() async {
        let probe = Probe()
        let old = Latch()
        let before = body("Мой", playlistID: "pl_f", ref: "sc:42")
        let after = body("Мой", playlistID: "pl_f", ref: "sc:99")
        XCTAssertEqual(ListCodeCache.key(userId: "u1", body: before), ListCodeCache.key(userId: "u1", body: after))
        let first = await share(before, wait: .milliseconds(10), probe: probe) {
            await old.wait()
            return .success("AbC1234")
        }
        XCTAssertEqual(first, .slow)
        let second = await share(after, probe: probe) { .success("AbC1234") }
        XCTAssertEqual(second, .ready(code: "AbC1234", cached: false))
        XCTAssertEqual(probe.fetches, 2, "изменённый состав не присоединяется к старому запросу")
        old.open()
        await ListShareFlow.settled()
    }

    func testFinishedRequestDoesNotDropNewerInflight() async {
        let probe = Probe()
        let list = body("Один", playlistID: "pl_h")
        let first = Latch()
        let second = Latch()
        _ = await share(list, wait: .milliseconds(10), probe: probe) { await first.wait(); return .success("AbC1234") }
        ListShareFlow.forgetInflight()
        _ = await share(list, wait: .milliseconds(10), probe: probe) { await second.wait(); return .success("AbC1234") }
        await waitFor { probe.fetches == 2 }
        first.open()
        await waitFor { self.cache.code(for: ListCodeCache.key(userId: "u1", body: list)) != nil }
        // код первого уже в кэше, но запись второго запроса жива — тап с тем же телом к нему присоединяется
        cache.clear()
        _ = await share(list, wait: .milliseconds(10), probe: probe) { .success("Zzz9999") }
        XCTAssertEqual(probe.fetches, 2)
        second.open()
        await ListShareFlow.settled()
    }

    func testChangedSnapshotAsksAgainAndNeverReturnsOldCode() async {
        let probe = Probe()
        _ = await share(body("Альбом"), probe: probe) { .success("AbC1234") }
        let out = await share(body("Альбом", ref: "sc:43"), probe: probe) { .success("Xyz7777") }
        XCTAssertEqual(out, .ready(code: "Xyz7777", cached: false))
        XCTAssertEqual(probe.fetches, 2)
    }

    func testOtherUserDoesNotGetCachedCode() async {
        let probe = Probe()
        let list = body("Мой", playlistID: "pl_c")
        _ = await share(list, user: "u1", probe: probe) { .success("AbC1234") }
        let out = await share(list, user: "u2", current: "u2", probe: probe) { .success("Qqq1111") }
        XCTAssertEqual(out, .ready(code: "Qqq1111", cached: false))
    }

    // MARK: порог, fallback, поздний ответ

    func testSlowAnswerIsFallbackAndLateCodeOnlyGoesToCache() async {
        let probe = Probe()
        let list = body("Медленный", playlistID: "pl_d")
        let server = Latch()
        let out = await share(list, wait: .milliseconds(10), probe: probe) {
            await server.wait()
            return .success("AbC1234")
        }
        XCTAssertEqual(out, .slow)
        XCTAssertNil(cache.code(for: ListCodeCache.key(userId: "u1", body: list)))
        server.open()
        await ListShareFlow.settled()
        XCTAssertEqual(cache.code(for: ListCodeCache.key(userId: "u1", body: list)), "AbC1234")
        // следующий тап — мгновенный, без ожидания запроса
        let again = await share(list, wait: .milliseconds(10), probe: probe) { .failure(.offline) }
        XCTAssertEqual(again, .ready(code: "AbC1234", cached: true))
    }

    func testTapWhileRequestRunsDoesNotStartSecondRequest() async {
        let probe = Probe()
        let list = body("Один запрос")
        let server = Latch()
        let slow: @MainActor () async -> ListShareFlow.Fetched = {
            await server.wait()
            return .success("AbC1234")
        }
        let first = await share(list, wait: .milliseconds(10), probe: probe, fetch: slow)
        XCTAssertEqual(first, .slow)
        let second = await share(list, wait: .milliseconds(10), probe: probe, fetch: slow)
        XCTAssertEqual(second, .slow)
        server.open()
        await ListShareFlow.settled()
        XCTAssertEqual(probe.fetches, 1, "второй тап присоединился к идущему запросу")
        let third = await share(list, probe: probe, fetch: slow)
        XCTAssertEqual(third, .ready(code: "AbC1234", cached: true))
    }

    func testFailuresAreFallbackAndNothingIsCached() async {
        let probe = Probe()
        let list = body("Сбой")
        let offline = await share(list, probe: probe) { .failure(.offline) }
        XCTAssertEqual(offline, .failed(.offline))
        let server = await share(list, probe: probe) { .failure(.server("boom")) }
        XCTAssertEqual(server, .failed(.server("boom")))
        XCTAssertNil(cache.code(for: ListCodeCache.key(userId: "u1", body: list)))
        XCTAssertEqual(probe.remembered, 0)
    }

    func testSignedOutIsFailureWithoutRequest() async {
        let probe = Probe()
        let out = await share(body("Без входа"), user: nil, probe: probe) { .success("AbC1234") }
        XCTAssertEqual(out, .failed(.signedOut))
        XCTAssertEqual(probe.fetches, 0)
    }

    func testLateCodeAfterAccountSwitchIsNotCached() async {
        let probe = Probe()
        let list = body("Смена аккаунта", playlistID: "pl_e")
        let server = Latch()
        let out = await share(list, current: "u2", wait: .milliseconds(10), probe: probe) {
            await server.wait()
            return .success("AbC1234")
        }
        XCTAssertEqual(out, .slow)
        server.open()
        await ListShareFlow.settled()
        XCTAssertEqual(probe.fetches, 1)
        XCTAssertNil(cache.code(for: ListCodeCache.key(userId: "u1", body: list)))
        XCTAssertEqual(probe.remembered, 0)
    }

    // MARK: номерок попытки на кнопке

    func testAttemptGateRejectsStaleAndRepeatedAnswers() {
        var gate = ShareAttemptGate()
        let first = gate.begin()
        XCTAssertTrue(gate.claim(first))
        XCTAssertFalse(gate.claim(first), "ответ принимается один раз")
        let second = gate.begin()
        gate.invalidate()
        XCTAssertFalse(gate.claim(second), "ушли с экрана или показан fallback — ответ не нужен")
        let third = gate.begin()
        XCTAssertFalse(gate.isCurrent(first))
        XCTAssertTrue(gate.claim(third))
    }
}
