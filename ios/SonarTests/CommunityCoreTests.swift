import XCTest
@testable import Sonar

/// «Сообщество» и групповые чаты: те же случаи, что `community.test.ts` и `groups-core.test.ts` на ПК.
final class CommunityCoreTests: XCTestCase {
    private func json(_ o: Any) -> Data { try! JSONSerialization.data(withJSONObject: o) }
    private func row(_ pos: Int, _ name: String, hours: Double = 1) -> [String: Any] {
        ["pos": pos, "user": ["username": name, "display_name": name.uppercased(), "avatar_url": NSNull(), "deep": pos == 1], "hours": hours, "plays": 3]
    }

    func testListenersParseAndJunk() {
        let l = CommunityCore.parseListeners(json(["period": "month", "scope": "friends", "updated_at": 5,
                                                   "items": [row(1, "mira", hours: 12.5), ["pos": 2, "user": [:]], row(3, "lev")],
                                                   "me": ["pos": 7, "hours": 0.4, "plays": 2]]))!
        XCTAssertEqual(l.period, .month)
        XCTAssertEqual(l.items.map(\.user.username), ["mira", "lev"])
        XCTAssertTrue(l.items[0].user.deep)
        XCTAssertEqual(l.me, ListenerMe(pos: 7, hours: 0.4, plays: 2))
        XCTAssertEqual(CommunityCore.parseListeners(json(["period": "x"]))?.period, .week)
    }

    func testOwnFooterOnlyWhenHidden() {
        let l = CommunityCore.parseListeners(json(["items": [row(1, "mira"), row(2, "me")], "me": ["pos": 2, "hours": 1, "plays": 3]]))!
        XCTAssertNil(CommunityCore.ownFooter(l, me: "me", shown: 10))
        XCTAssertEqual(CommunityCore.ownFooter(l, me: "me", shown: 1), ListenerMe(pos: 2, hours: 1, plays: 3))
    }

    func testShareAndHours() {
        XCTAssertEqual(CommunityCore.share(5, top: 10), 0.5)
        XCTAssertEqual(CommunityCore.share(12, top: 10), 1)
        XCTAssertEqual(CommunityCore.share(3, top: 0), 0)
        XCTAssertEqual(CommunityCore.hoursLabel(12.5, locale: Locale(identifier: "ru")), "12,5")
        XCTAssertEqual(CommunityCore.hoursLabel(130.4, locale: Locale(identifier: "en")), "130")
        XCTAssertEqual(CommunityCore.hoursLabel(0.04, locale: Locale(identifier: "en")), "< 0.1")
    }

    func testBarWidthKeepsTwoRadiiAndStaysInside() {
        XCTAssertEqual(CommunityCore.barWidth(share: 0.5, available: 200, thickness: 3), 100)
        XCTAssertEqual(CommunityCore.barWidth(share: 0, available: 200, thickness: 3), 3)
        XCTAssertEqual(CommunityCore.barWidth(share: 0.001, available: 200, thickness: 3), 3)
        XCTAssertEqual(CommunityCore.barWidth(share: 1, available: 200, thickness: 3), 200)
        XCTAssertEqual(CommunityCore.barWidth(share: 1, available: 2, thickness: 3), 2)
        XCTAssertEqual(CommunityCore.barWidth(share: 0.5, available: -5, thickness: 3), 0)
    }

    func testJunkNumbersAndFlagsLikePC() {
        XCTAssertNil(CommunityCore.parseListeners(Data("null".utf8)))
        let l = CommunityCore.parseListeners(json(["items": [["pos": true, "user": ["username": "a", "deep": 1], "hours": 1, "plays": 1e300],
                                                             ["pos": 0, "user": ["username": "b"], "hours": 1, "plays": 1]]]))!
        XCTAssertEqual(l.items[0].pos, 1, "true — не число: место по порядку, как num(o.pos, i + 1) на ПК")
        XCTAssertFalse(l.items[0].user.deep, "deep: 1 — не true")
        XCTAssertEqual(l.items[0].plays, Int.max, "огромное число не роняет приложение")
        XCTAssertEqual(l.items[1].pos, 0, "число — как прислал сервер, даже ноль")
        XCTAssertNil(CommunityCore.ownFooter(CommunityCore.parseListeners(json(["items": [row(1, "mira")]]))!, me: "me", shown: 10))
        XCTAssertEqual(CommunityCore.hoursLabel(0, locale: Locale(identifier: "en")), "0")
        XCTAssertEqual(CommunityCore.hoursLabel(1234, locale: Locale(identifier: "en")), "1,234")
    }

    func testPlaylistsSkipWithoutCode() {
        let p = CommunityCore.parsePlaylists(json(["items": [["code": "ab12", "kind": "album", "title": "X", "owner": ["username": "mira"],
                                                               "covers": ["a", "b", "c", "d", "e", 5], "opens": 3], ["title": "нет кода"]]]))
        XCTAssertEqual(p.count, 1)
        XCTAssertTrue(p[0].album)
        XCTAssertEqual(p[0].covers, ["a", "b", "c", "d"])
        XCTAssertEqual(p[0].owner?.displayName, "mira")
    }

    func testGroupMessageToDMShape() {
        let m: [String: Any] = ["id": "m_1", "chat_id": "public", "from": "mira",
                                "author": ["username": "mira", "display_name": "Мира", "deep": true], "text": "привет",
                                "attachments": [["kind": "track", "ref": "sc:1", "title": "T", "artist": "A"], ["kind": "room", "room_id": "r"]],
                                "sent_at": 5, "deleted": false]
        let r = GroupsCore.message(m)!
        XCTAssertEqual(r.message.threadID, "g:public")
        XCTAssertEqual(r.message.attachments.count, 1)
        XCTAssertEqual(r.author?.displayName, "Мира")
        XCTAssertNil(GroupsCore.message(["id": "x"]))
    }

    func testGroupsOrderAndLocks() {
        let g = GroupsCore.parse(json(["chats": [["id": "deep", "can_write": true], ["id": "zzz"], ["id": "public", "can_write": true, "unread": 2]],
                                       "muted": false]))!
        XCTAssertEqual(g.chats.map(\.id), [.public, .deep])
        XCTAssertNil(GroupsCore.lock(g.chats[0], state: g, now: 10))
        XCTAssertNil(GroupsCore.lock(g.chats[1], state: g, now: 10))
        var muted = g
        muted.muted = true
        muted.mutedUntil = 20
        XCTAssertEqual(GroupsCore.lock(g.chats[0], state: muted, now: 10), .muted(until: 20))
        XCTAssertNil(GroupsCore.lock(g.chats[0], state: muted, now: 30))          // мут истёк
        muted.mutedUntil = nil
        XCTAssertEqual(GroupsCore.lock(g.chats[0], state: muted, now: 30), .muted(until: nil))
        XCTAssertEqual(GroupsCore.chat(of: "g:deep"), .deep)
        XCTAssertNil(GroupsCore.chat(of: "t_abc"))
    }

    func testRemovedNewsChatFallsBackToPublic() {
        XCTAssertEqual(GroupsCore.safeThread("g:news"), "g:public")
        XCTAssertEqual(GroupsCore.safeThread("g:deep"), "g:deep")
        XCTAssertEqual(GroupsCore.safeThread("t_abc"), "t_abc")
        XCTAssertNil(GroupsCore.chat(of: "g:news"))
        let g = GroupsCore.parse(json(["chats": [["id": "news", "unread": 9], ["id": "public", "unread": 1], ["id": "deep", "unread": 2]], "muted": false]))!
        XCTAssertEqual(g.chats.map(\.id), [.public, .deep])
        XCTAssertEqual(g.chats.reduce(0) { $0 + $1.unread }, 3)
    }

    func testVisibleUnreadAndReadAt() {
        func m(_ id: String, _ th: String, _ from: String, _ at: Int, deleted: Bool = false) -> DMMessage {
            DMMessage(id: id, threadID: th, from: from, text: "x", attachments: [], replyTo: nil, sentAt: at, editedAt: nil, deleted: deleted)
        }
        let pub = GroupChat(id: .public, last: nil, unread: 0, myReadAt: 4, canWrite: true)
        let all = [m("1", "g:public", "a", 5), m("2", "g:public", "me", 6), m("3", "g:public", "a", 7, deleted: true),
                   m("4", "g:public", "a", 8), m("5", "g:deep", "a", 9)]
        XCTAssertEqual(GroupsCore.visible(all, chats: [pub]).map(\.id), ["1", "2", "3", "4"])
        XCTAssertEqual(GroupsCore.unread(pub, messages: all, me: "me"), 2)
        var served = pub
        served.unread = 5
        served.myReadAt = 100
        XCTAssertEqual(GroupsCore.unread(served, messages: all, me: "me"), 5)
        XCTAssertEqual(GroupsCore.readAt(all, thread: "g:public", now: 3), 8)
        XCTAssertEqual(GroupsCore.readAt(all, thread: "g:public", now: 50), 50)
    }
}
