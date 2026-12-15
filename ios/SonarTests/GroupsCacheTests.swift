import XCTest
@testable import Sonar

/// Кэш групповых чатов «Сообщество»: сервер не ответил — показываем последний удачный ответ этого же аккаунта.
final class GroupsCacheTests: XCTestCase {
    private func payload(unread: Int = 2, text: String = "привет") -> Data {
        let last: [String: Any] = ["id": "m1", "chat_id": "public", "from": "mira", "text": text, "sent_at": 100]
        let body: [String: Any] = ["chats": [["id": "public", "unread": unread, "can_write": true, "last": last]], "muted": false]
        return try! JSONSerialization.data(withJSONObject: body)
    }

    func testRoundTripKeepsPayload() {
        let raw = payload()
        let file = GroupsCache.encode(owner: "me", payload: raw, now: 5)!
        XCTAssertEqual(GroupsCache.decode(file, owner: "me"), raw)
        let state = GroupsCore.parse(GroupsCache.decode(file, owner: "me")!)
        XCTAssertEqual(state?.chats.first?.last?.text, "привет")
        XCTAssertEqual(state?.chats.first?.unread, 2)
    }

    func testOldCacheWithRemovedNewsChatStillDecodes() {
        let body: [String: Any] = ["chats": [["id": "news", "unread": 5, "can_write": false], ["id": "public", "unread": 2, "can_write": true]], "muted": false]
        let raw = try! JSONSerialization.data(withJSONObject: body)
        let file = GroupsCache.encode(owner: "me", payload: raw, now: 5)!
        let state = GroupsCore.parse(GroupsCache.decode(file, owner: "me")!)
        XCTAssertEqual(state?.chats.map(\.id), [.public])
        XCTAssertEqual(GroupsCache.resolve(fresh: nil, cached: raw)?.state.chats.count, 1)
    }

    func testOtherAccountAndJunkGiveNothing() {
        let file = GroupsCache.encode(owner: "me", payload: payload(), now: 5)!
        XCTAssertNil(GroupsCache.decode(file, owner: "other"))
        XCTAssertNil(GroupsCache.decode(file, owner: ""))
        XCTAssertNil(GroupsCache.encode(owner: "", payload: payload(), now: 5))
        XCTAssertNil(GroupsCache.decode(Data("не json".utf8), owner: "me"))
        // внутри не ответ /groups
        let bad = GroupsCache.encode(owner: "me", payload: Data("[]".utf8), now: 5)!
        XCTAssertNil(GroupsCache.decode(bad, owner: "me"))
    }

    func testFreshBeatsCacheAndClearsStale() {
        let pick = GroupsCache.resolve(fresh: payload(unread: 7), cached: payload(unread: 1))!
        XCTAssertFalse(pick.stale)
        XCTAssertEqual(pick.state.chats.first?.unread, 7)
    }

    func testFailureFallsBackToCacheAsStale() {
        let pick = GroupsCache.resolve(fresh: nil, cached: payload(unread: 1))!
        XCTAssertTrue(pick.stale)
        XCTAssertEqual(pick.state.chats.first?.unread, 1)
        // ответ пришёл, но не разобрался (прокси отдал страницу) — это тоже «не ответил»
        XCTAssertTrue(GroupsCache.resolve(fresh: Data("<html>".utf8), cached: payload())!.stale)
    }

    func testNothingToShow() {
        XCTAssertNil(GroupsCache.resolve(fresh: nil, cached: nil))
        XCTAssertNil(GroupsCache.resolve(fresh: Data("x".utf8), cached: Data("y".utf8)))
    }

    func testFileOnDisk() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("groups-cache-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: dir) }
        let file = dir.appendingPathComponent("Sonar/groups-cache.json")
        XCTAssertNil(GroupsCache.read(owner: "me", file: file))
        GroupsCache.write(owner: "me", payload: payload(), now: 5, file: file)
        XCTAssertNotNil(GroupsCache.read(owner: "me", file: file))
        XCTAssertNil(GroupsCache.read(owner: "other", file: file))
        GroupsCache.clear(file: file)
        XCTAssertFalse(FileManager.default.fileExists(atPath: file.path))
        XCTAssertNil(GroupsCache.read(owner: "me", file: file))
        GroupsCache.clear(file: file) // повторно и без файла — тихо
    }
}
