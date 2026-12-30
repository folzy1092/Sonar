import Foundation
import XCTest
@testable import Sonar

final class SearchHistoryTests: XCTestCase {
    func testPendingSearchRequiresTheSameSessionAndUnchangedMode() {
        let seed = SearchSeed(text: "Север", owner: "A|1", offlineRevision: 9)
        for (owner, revision) in [("B|2", 9), ("A|3", 9), ("A|1", 10), ("A|1", 11)] {
            var pending: SearchSeed? = seed
            XCTAssertNil(SearchSeed.consume(seed, pending: &pending, owner: owner, offlineRevision: UInt64(revision)))
            XCTAssertNil(pending)
        }
        let newer = SearchSeed(text: "Север", owner: "A|1", offlineRevision: 9)
        var pending: SearchSeed? = newer
        XCTAssertNil(SearchSeed.consume(seed, pending: &pending, owner: "A|1", offlineRevision: 9))
        XCTAssertEqual(pending, newer)
        XCTAssertEqual(SearchSeed.consume(newer, pending: &pending, owner: "A|1", offlineRevision: 9), "Север")
        XCTAssertNil(SearchSeed.consume(newer, pending: &pending, owner: "A|1", offlineRevision: 9))
    }

    @MainActor
    func testAccountSwitchGuestUnknownOldValuesAndClearing() async throws {
        let suite = "sonar.tests.search.\(UUID())"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        defaults.set("Старая запись", forKey: "search.history")
        var active = (owner: "A|1", scope: SearchHistory.Scope.account("server1-A"))
        let history = SearchHistory(defaults: defaults) { active }
        XCTAssertEqual(history.items(owner: "A|1"), [])
        history.remember("Север", owner: "A|1")
        history.remember("https://soundcloud.com/fixture/audio", owner: "A|1")
        XCTAssertEqual(history.items(owner: "A|1"), ["Север"])
        active = ("B|2", .account("server1-B"))
        XCTAssertTrue(history.items(owner: "A|1").isEmpty)
        XCTAssertTrue(history.items(owner: "B|2").isEmpty)
        history.remember("Юг", owner: "B|2")
        history.clear(owner: "A|1")
        XCTAssertEqual(history.items(owner: "B|2"), ["Юг"])
        active = ("guest|3", .guest)
        XCTAssertTrue(history.items(owner: "guest|3").isEmpty)
        history.remember("Гость", owner: "guest|3")
        active = ("unknown|4", .unverified)
        history.remember("Неизвестный", owner: "unknown|4")
        XCTAssertTrue(history.items(owner: "unknown|4").isEmpty)
        active = ("other|5", .account("server2-A"))
        XCTAssertTrue(history.items(owner: "other|5").isEmpty)
        active = ("A|6", .account("server1-A"))
        history.forget("Север", owner: "A|1")
        history.remember("Запоздалый ответ", owner: "A|1")
        XCTAssertEqual(history.items(owner: "A|6"), ["Север"])
        history.clear(owner: "A|6")
        XCTAssertTrue(history.items(owner: "A|6").isEmpty)
        active = ("B|7", .account("server1-B"))
        let restored = SearchHistory(defaults: defaults) { active }
        XCTAssertEqual(restored.items(owner: "B|7"), ["Юг"])
        XCTAssertEqual(defaults.string(forKey: "search.history"), "Старая запись")
    }

    @MainActor
    func testKeepLastTwentyWithoutLosingUnicodeOrNewlines() async throws {
        let suite = "sonar.tests.search.\(UUID())"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let history = SearchHistory(defaults: defaults) { ("owner", .guest) }
        for n in 0..<25 { history.remember("Песня \(n)", owner: "owner") }
        history.remember("Песня 8", owner: "owner")
        history.remember("Жовтий\nдощ", owner: "owner")
        let items = history.items(owner: "owner")
        XCTAssertEqual(items.count, 20)
        XCTAssertEqual(Array(items.prefix(3)), ["Жовтий\nдощ", "Песня 8", "Песня 24"])
        XCTAssertEqual(items.filter { $0 == "Песня 8" }.count, 1)
    }

    @MainActor
    func testMultilineHistoryPreservesTextButRejectsEmbeddedLinksAndControls() async throws {
        let suite = "sonar.tests.search.\(UUID())"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let history = SearchHistory(defaults: defaults) { ("owner", .guest) }
        let text = "Первый\r\nВторой"
        history.remember(text, owner: "owner")
        let rejected = ["Песня\nhttps://music.apple.com/fixture", "Трек\r\nVK.COM", "Песня\nSoundCloud.com/a/b", "Песня\u{0000}текст"]
        for query in rejected { history.remember(query, owner: "owner") }
        XCTAssertEqual(history.items(owner: "owner"), [text])
        defaults.set([text] + rejected, forKey: "search.history.v2.guest")
        XCTAssertEqual(history.items(owner: "owner"), [text])
        XCTAssertFalse(ServiceLink.isTextQuery(text))
    }

}
