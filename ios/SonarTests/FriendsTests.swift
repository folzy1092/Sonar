import XCTest
@testable import Sonar

/// Друзья на iPhone — те же правила, что ПК `friends-core.test.ts`.
final class FriendsTests: XCTestCase {
    private func rel(_ kind: FriendRelation.Kind, can: Bool? = nil) -> FriendRelation {
        FriendRelation(relation: kind, requestID: "fr_1", mutual: 0, canRequest: can)
    }

    func testRelationButton() {
        XCTAssertEqual(FriendsCore.button(rel(.none, can: true))?.action, .send)
        XCTAssertNil(FriendsCore.button(rel(.none, can: false))?.action)
        XCTAssertEqual(FriendsCore.button(rel(.pendingOut))?.label, "Запрос отправлен")
        XCTAssertEqual(FriendsCore.button(rel(.pendingIn))?.action, .accept)
        XCTAssertEqual(FriendsCore.button(rel(.friend))?.label, "В друзьях")
        XCTAssertNil(FriendsCore.button(rel(.me)))
        XCTAssertNil(FriendsCore.button(nil))
    }

    func testLivePosition() {
        let np = FriendNowTrack(ref: "sc:1", title: "t", artist: "a", coverURL: nil, durationMs: nil, positionMs: 1000, updatedAt: 10_000)
        XCTAssertEqual(FriendsCore.livePosition(np, serverNow: 12_000, elapsedMs: 500), 3500)
        var short = np
        short.durationMs = 2000
        XCTAssertEqual(FriendsCore.livePosition(short, serverNow: 12_000), 2000)
    }

    func testDecodeRelationAndNick() throws {
        let json = #"{"relation":"pending_in","request_id":"fr_x","mutual":2}"#
        let r = try JSONDecoder().decode(FriendRelation.self, from: Data(json.utf8))
        XCTAssertEqual(r.relation, .pendingIn)
        XCTAssertEqual(r.mutual, 2)
        let me = try JSONDecoder().decode(FriendRelation.self, from: Data(#"{"relation":"self","request_id":null,"mutual":null}"#.utf8))
        XCTAssertEqual(me.relation, .me)
        XCTAssertEqual(FriendsCore.cleanNick(" @Dasha.K "), "dasha.k")
    }

    func testCollabOwnership() {
        var p = SonarPlaylist(id: "pl_1", name: "M", tracks: [], hidden: false, sourceRef: nil, createdAt: 0, updatedAt: 0)
        XCTAssertFalse(p.isCollab)
        XCTAssertTrue(p.owned(by: "mira"))   // обычный — мой
        p.owner = "mira"
        p.collaborators = ["kostya"]
        XCTAssertTrue(p.isCollab)
        XCTAssertTrue(p.owned(by: "mira"))
        XCTAssertFalse(p.owned(by: "kostya"))
    }
}
