import UIKit
import XCTest
@testable import Sonar

/// Друзья на iPhone — те же правила, что ПК `friends-core.test.ts`.
final class FriendsTests: XCTestCase {
    private func rel(_ kind: FriendRelation.Kind, can: Bool? = nil) -> FriendRelation {
        FriendRelation(relation: kind, requestID: "fr_1", mutual: 0, canRequest: can)
    }

    func testSharedArtistDecodingRequiresARealVerifiedRef() throws {
        let json = #"{"percent":50,"level":"some","artists":[{"name":"old"},{"name":"old id","ref":"sca:8","avatar_url":"https://img.example/old"},{"name":"valid","ref":"sca:8","ref_verified":true,"avatar_url":"https://img.example/photo","cover_url":"https://img.example/cover"},{"name":"bad","ref":"sca:8/other","ref_verified":true}],"tracks":[]}"#
        let row = try JSONDecoder().decode(ServerTaste.self, from: Data(json.utf8)).artists
        XCTAssertEqual(row.map(\.verifiedRef), [nil, nil, "sca:8", nil])
        XCTAssertEqual(row[2].avatarURL, "https://img.example/photo")
        XCTAssertEqual(row[2].coverURL, "https://img.example/cover")
    }

    @MainActor
    func testEightPortraitTilesClassifyDecodedPixelsNotHints() async throws {
        let pixels = UIGraphicsImageRenderer(size: CGSize(width: 4, height: 4)).pngData { ctx in
            UIColor.blue.setFill(); ctx.fill(CGRect(x: 0, y: 0, width: 4, height: 4))
        }
        var portraits = 0, covers = 0, missing = 0, lookups: [String] = []
        for i in 0..<8 {
            let artist = FriendProfile.TopArtist(name: "Fixture", ref: "sca:\(i + 1)",
                avatarURL: "https://tile.invalid/photo/\(i)", coverURL: "https://tile.invalid/cover/\(i)",
                plays: nil, refVerified: i < 6)
            let result = await FriendPortraitResolution.resolve(artist, current: { true }, header: { ref in
                lookups.append(ref)
                return URL(string: "https://tile.invalid/fresh/\(i)")
            }, decode: { url in
                let direct = url.path.hasPrefix("/photo") && i < 4
                let fresh = url.path.hasPrefix("/fresh") && i < 6
                let cover = url.path.hasPrefix("/cover") && i == 6
                return UIImage(data: direct || fresh || cover ? pixels : Data([0, 1]))
            })
            switch result?.1 { case .portrait?: portraits += 1; case .cover?: covers += 1; case nil: missing += 1 }
        }
        XCTAssertEqual([portraits, covers, missing], [6, 1, 1])
        XCTAssertEqual(lookups, ["sca:5", "sca:6"])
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
