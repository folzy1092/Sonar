import XCTest
@testable import Sonar

/// «Новинки исполнителей» на iPhone (`Core/Home/Releases.swift`, `App/ReleaseNotifier.swift`) — зеркало
/// ПК `windows/src/lib/new-releases.test.ts`: что свежее, что ещё не видели, склейка ленты, даты SoundCloud.
final class ReleaseMathTests: XCTestCase {
    private let zone = TimeZone(identifier: "Europe/Riga")!

    private var now: Date {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = zone
        return calendar.date(from: DateComponents(year: 2026, month: 11, day: 22, hour: 12))!
    }

    private func item(_ ref: String, _ released: String, kind: ReleaseItem.Kind = .album) -> ReleaseItem {
        ReleaseItem(ref: ref, kind: kind, title: ref, artist: "ШИПЫ", coverURL: nil, released: released, track: nil)
    }

    func testFreshIsLastWeekNotFuture() {
        XCTAssertTrue(ReleaseMath.isFresh("2026-11-22", now: now, timeZone: zone))
        XCTAssertTrue(ReleaseMath.isFresh("2026-11-16", now: now, timeZone: zone))
        XCTAssertFalse(ReleaseMath.isFresh("2026-11-14", now: now, timeZone: zone))
        XCTAssertFalse(ReleaseMath.isFresh("2026-11-30", now: now, timeZone: zone))
        XCTAssertFalse(ReleaseMath.isFresh("мусор", now: now, timeZone: zone))
        XCTAssertFalse(ReleaseMath.isFresh("", now: now, timeZone: zone))
    }

    func testAfterPageNotMoreThanEveryFiveMinutes() {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        XCTAssertTrue(ReleaseMath.afterPageDue(last: nil, now: now))
        XCTAssertFalse(ReleaseMath.afterPageDue(last: now.addingTimeInterval(-60), now: now))
        XCTAssertTrue(ReleaseMath.afterPageDue(last: now.addingTimeInterval(-ReleaseMath.afterPageGap), now: now))
    }

    func testUnseenFreshKeepsFeedOrder() {
        let feed = [item("a", "2026-11-21"), item("b", "2026-11-20"), item("c", "2026-11-01")]
        XCTAssertEqual(ReleaseMath.unseenFresh(feed, seen: ["a"], now: now, timeZone: zone).map(\.ref), ["b"])
        XCTAssertEqual(ReleaseMath.unseenFresh(feed, seen: [], now: now, timeZone: zone).map(\.ref), ["a", "b"])
    }

    func testMergeDedupesSortsAndLimits() {
        let first = [item("a", "2026-11-01"), item("b", "2026-11-20")]
        let second = [item("b", "2026-11-20"), item("c", "2026-11-10", kind: .track)]
        XCTAssertEqual(ReleaseMath.merge([first, second]).map(\.ref), ["b", "c", "a"])
        XCTAssertEqual(ReleaseMath.merge([first, second], limit: 2).map(\.ref), ["b", "c"])
        XCTAssertTrue(ReleaseMath.merge([]).isEmpty)
    }

    func testSoundCloudDateFallsBack() throws {
        func date(_ json: String) throws -> String? {
            ReleaseMath.soundCloudDate(try JSONValue(data: Data(json.utf8)))
        }
        XCTAssertEqual(try date(#"{"release_date": "2026-11-20T00:00:00Z", "created_at": "2026-11-01T10:00:00Z"}"#), "2026-11-20")
        XCTAssertEqual(try date(#"{"display_date": "2026-11-18T09:00:00Z", "created_at": "2026-11-01T10:00:00Z"}"#), "2026-11-18")
        XCTAssertEqual(try date(#"{"created_at": "2026/11/01 10:00:00 +0000"}"#), "2026/11/01")
        XCTAssertNil(try date(#"{"release_date": "2026"}"#))
        XCTAssertNil(try date(#"{"id": 1}"#))
    }

    func testRememberAppendsAndCaps() {
        XCTAssertEqual(ReleaseMath.remember(["b", "c", "b"], in: ["a", "b"]), ["a", "b", "c"])
        let many = (0 ..< 700).map { "r\($0)" }
        let kept = ReleaseMath.remember(["new"], in: many)
        XCTAssertEqual(kept.count, ReleaseMath.seenLimit)
        XCTAssertEqual(kept.last, "new")
        XCTAssertFalse(kept.contains("r0"))
    }

    @MainActor
    func testReleaseMemoryAndSyncAreScopedByOwnerAndServer() throws {
        let name = UUID().uuidString
        let storage = try XCTUnwrap(UserDefaults(suiteName: name))
        defer { storage.removePersistentDomain(forName: name) }
        final class Owner { var scope = "guest" }
        let owner = Owner()
        let settings = SettingsStore(storage: storage, owner: { owner.scope })
        for key in ["notify.releases_seen", "notify.releases_toasted"] {
            owner.scope = "guest"
            settings.set(key, .string("old"))
            owner.scope = "serverA/user1"
            XCTAssertNil(settings.storedValues[key])
            settings.set(key, .string("a"))
            for other in ["serverB/user1", "serverA/user2"] {
                owner.scope = other
                XCTAssertEqual(settings.string(key), "")
                XCTAssertNil(settings.storedValues[key])
                settings.set(key, .string("other"), fromSync: true)
            }
            owner.scope = "serverA/user1"
            XCTAssertEqual(settings.storedValues[key], .string("a"))
            XCTAssertFalse(settings.storedValues.keys.contains { $0.hasPrefix("local.releases") })
            settings.remove(key)
            XCTAssertNil(settings.storedValues[key])
        }
    }

    func testNotificationLinksOpenAlbumOrPlayTrack() {
        let album = item("ym-album:123", "2026-11-21")
        let track = item("sc:42", "2026-11-21", kind: .track)
        XCTAssertEqual(DeepLink(ReleaseNotifier.link(album)!), .album("ymalb:123"))
        XCTAssertEqual(DeepLink(ReleaseNotifier.link(track)!), .track("sc:42"))
    }

    // MARK: - Записи (FIXES Э5в §2): общий пример с ПК `windows/src/lib/release-groups.fixture.json`

    private struct FixtureItem: Decodable {
        let ref: String
        let kind: ReleaseItem.Kind
        let title: String
        let artist: String
        let cover_url: String?
        let released: String
        let track: Track?

        var item: ReleaseItem {
            ReleaseItem(ref: ref, kind: kind, title: title, artist: artist, coverURL: cover_url, released: released, track: track)
        }
    }

    private struct FixtureGroup: Decodable {
        let key: String
        let kind: String
        let ref: String
        let title: String
        let count: Int
    }

    private struct Fixture: Decodable {
        let items: [FixtureItem]
        let groups: [FixtureGroup]
    }

    private func fixture() throws -> Fixture {
        let url = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("windows/src/lib/release-groups.fixture.json")
        try XCTSkipUnless(FileManager.default.fileExists(atPath: url.path), "нет общего примера рядом с тестами")
        return try JSONDecoder().decode(Fixture.self, from: Data(contentsOf: url))
    }

    func testSharedReleaseRequiresEvidenceAndRetainsBothReferences() throws {
        func album(_ ref: String, _ cover: String?, _ title: String = "Север") -> ReleaseItem {
            ReleaseItem(ref: ref, kind: .album, title: title, artist: "ШИПЫ", coverURL: cover, released: "2026-11-21", track: nil)
        }
        let a = album("ym:11", "cover-a")
        let b = album("sp:22", "cover-a")
        let groups = ReleaseMath.group([a, b])
        XCTAssertEqual(groups.count, 1)
        let merged = try XCTUnwrap(groups.first)
        XCTAssertTrue(ReleaseMath.groupKnown(merged, known: [b.ref]))
        XCTAssertTrue(ReleaseMath.groupMarks(merged).contains(b.ref))
        for other in [album("sp:22", nil), album("ym:12", "cover-a"), album("sp:22", "cover-a", "Север (Live)")] {
            XCTAssertEqual(ReleaseMath.group([a, other]).count, 2)
        }
    }

    func testGroupMatchesPCFixture() throws {
        let fx = try fixture()
        let got = ReleaseMath.group(fx.items.map(\.item))
        XCTAssertFalse(fx.groups.isEmpty)
        XCTAssertEqual(got.count, fx.groups.count)
        for (g, want) in zip(got, fx.groups) {
            XCTAssertEqual(g.key, want.key)
            XCTAssertEqual(g.kind.rawValue, want.kind, want.key)
            XCTAssertEqual(g.ref, want.ref, want.key)
            XCTAssertEqual(g.title, want.title, want.key)
            XCTAssertEqual(g.count, want.count, want.key)
        }
    }

    func testLateTrackInAlbumDoesNotRemind() throws {
        let items = try fixture().items.map(\.item)
        let album = try XCTUnwrap(ReleaseMath.group(items).first)
        let known = Set(ReleaseMath.groupMarks(album))
        let source = try XCTUnwrap(items.first { $0.kind == .track && $0.track?.album != nil })
        var bonusTrack = try XCTUnwrap(source.track)
        bonusTrack.ref = "ym:1999"
        let bonus = ReleaseItem(ref: "ym:1999", kind: .track, title: "Бонус", artist: source.artist,
                                coverURL: nil, released: source.released, track: bonusTrack)
        let later = try XCTUnwrap(ReleaseMath.group(items + [bonus]).first)
        XCTAssertEqual(later.count, 9)
        XCTAssertTrue(ReleaseMath.groupKnown(later, known: known))
    }

    func testOldRefMemoryRecognisesDayGroup() throws {
        let day = try XCTUnwrap(ReleaseMath.group(try fixture().items.map(\.item)).first { $0.kind == .tracks })
        XCTAssertTrue(ReleaseMath.groupKnown(day, known: ["sc:500", "sc:501", "sc:502"]))
        XCTAssertFalse(ReleaseMath.groupKnown(day, known: ["sc:500"]))
    }

    func testUnseenGroupsGiveOneNoticePerAlbum() throws {
        let items = try fixture().items.map(\.item)
        // фикстура — 2026-12-04…02; «сейчас» — 5 декабря
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = zone
        let today = try XCTUnwrap(calendar.date(from: DateComponents(year: 2026, month: 12, day: 5, hour: 12)))
        let fresh = ReleaseMath.unseenGroups(items, seen: [], now: today, timeZone: zone)
        XCTAssertEqual(fresh.map(\.key), ["album:ym:album:100", "album:ym:album:201", "album:sp:album:300",
                                          "day:тихий:2026-12-02"])
        let after = Set(fresh.flatMap(ReleaseMath.groupMarks))
        XCTAssertTrue(ReleaseMath.unseenGroups(items, seen: after, now: today, timeZone: zone).isEmpty)
    }

    /// FIXES Э5в §2: телефон уведомляет не больше `limit`; то, что в «увидел» (колокольчик ПК) или «уведомили», пропускает;
    /// в «уведомили» попадает только реально отправленное — остальное остаётся новым.
    func testNoticePlanSendsLimitedAndMarksOnlySent() throws {
        let items = try fixture().items.map(\.item)
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = zone
        let today = try XCTUnwrap(calendar.date(from: DateComponents(year: 2026, month: 12, day: 5, hour: 12)))
        let all = ["album:ym:album:100", "album:ym:album:201", "album:sp:album:300", "day:тихий:2026-12-02"]

        let first = ReleaseMath.groupsToNotify(items, seen: [], toasted: [], now: today, limit: 3, timeZone: zone)
        XCTAssertEqual(first.map(\.key), Array(all.prefix(3)))

        // разрешения нет / уведомление не ушло: ничего не отправлено → в «уведомили» ничего не пишем
        XCTAssertEqual(ReleaseMath.toastedAfter(sent: [], toasted: ["x"], limit: 300), ["x"])

        // отправили первые три: в память — их ключи и строки; четвёртая осталась новой и уйдёт в следующую проверку
        let toasted = ReleaseMath.toastedAfter(sent: first, toasted: ["x"], limit: 300)
        XCTAssertEqual(Array(toasted.prefix(2)), ["x", "album:ym:album:100"])
        XCTAssertFalse(toasted.contains("day:тихий:2026-12-02"))
        let next = ReleaseMath.groupsToNotify(items, seen: [], toasted: toasted, now: today, limit: 3, timeZone: zone)
        XCTAssertEqual(next.map(\.key), ["day:тихий:2026-12-02"])

        // ПК открыл колокольчик («увидел») — телефон об этом не говорит, хотя «уведомили» пусто
        let seenOnPC = ["album:ym:album:100", "album:ym:album:201"]
        let rest = ReleaseMath.groupsToNotify(items, seen: seenOnPC, toasted: [], now: today, limit: 3, timeZone: zone)
        XCTAssertEqual(rest.map(\.key), ["album:sp:album:300", "day:тихий:2026-12-02"])
        XCTAssertTrue(ReleaseMath.groupsToNotify(items, seen: [], toasted: [], now: today, limit: 0, timeZone: zone).isEmpty)
    }

    func testGroupLinks() throws {
        let groups = ReleaseMath.group(try fixture().items.map(\.item))
        XCTAssertEqual(DeepLink(ReleaseNotifier.link(groups[0])!), .album("ymalb:100"))
        // В фикстуре сокращённый Spotify ID: внешней ссылкой его не принимаем.
        XCTAssertNil(DeepLink(ReleaseNotifier.link(groups[2])!))
        XCTAssertEqual(DeepLink(try XCTUnwrap(URL(string: "sonar://track/sp:0123456789ABCDEFGHIJKL"))),
                       .track("sp:0123456789ABCDEFGHIJKL"))
    }
}
