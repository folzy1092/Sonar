import XCTest
@testable import Sonar

/// Места в Sonar Deep на iPhone — те же правила, что ПК `deep-seats.test.ts`.
final class DeepSeatsTests: XCTestCase {
    private func decode(_ json: String) throws -> DeepSubscriptionState {
        try JSONDecoder().decode(DeepSubscriptionState.self, from: Data(json.utf8))
    }

    func testDecodeOwnerWithCandidates() throws {
        let state = try decode("""
        {"deep":true,"plan":"pod","ends_at":1790000000000,"via":"own","owner":null,"balance":0,"payments_enabled":true,
         "seats":{"total":2,
           "members":[{"username":"kostya","display_name":"Костя","avatar_url":null,"active":true},
                      {"username":"mira","display_name":"Мира","avatar_url":"https://x/a.jpg","active":false}],
           "candidates":[{"username":"dasha","display_name":"Даша","avatar_url":null}]}}
        """)
        XCTAssertTrue(state.deep)
        XCTAssertEqual(state.plan, "pod")
        XCTAssertEqual(state.endsAt, 1_790_000_000_000)
        XCTAssertFalse(state.isSeat)
        let seats = try XCTUnwrap(state.seats)
        XCTAssertEqual(seats.total, 2)
        XCTAssertEqual(seats.free, 0)
        XCTAssertEqual(seats.members.map(\.username), ["kostya", "mira"])
        XCTAssertEqual(seats.members.map(\.active), [true, false])
        XCTAssertEqual(seats.members[1].avatarURL, "https://x/a.jpg")
        XCTAssertEqual(DeepSeatsCore.candidates(seats).map(\.username), ["dasha"])
        XCTAssertNil(DeepSeatsCore.candidates(seats).first?.active)
    }

    func testDecodeWithoutCandidates() throws {
        // старый сервер: поля `candidates` нет
        let state = try decode(#"{"deep":true,"plan":"echo","ends_at":null,"via":"own","owner":null,"seats":{"total":1,"members":[]}}"#)
        let seats = try XCTUnwrap(state.seats)
        XCTAssertNil(seats.candidates)
        XCTAssertEqual(seats.free, 1)
        XCTAssertEqual(DeepSeatsCore.candidates(seats), [])
        XCTAssertEqual(DeepSeatsCore.candidates(nil), [])
    }

    func testDecodeSeatInSomeoneElsesSubscription() throws {
        let state = try decode("""
        {"deep":true,"plan":"fleet","ends_at":1790000000000,"via":"seat",
         "owner":{"username":"folzy","display_name":"Folzy","avatar_url":null},"seats":null,"balance":0,"payments_enabled":true}
        """)
        XCTAssertTrue(state.isSeat)
        XCTAssertEqual(state.owner?.username, "folzy")
        XCTAssertNil(state.seats)
    }

    func testEmptyNote() {
        XCTAssertEqual(DeepSeatsCore.emptyNote(friendsCount: nil), .unknown)
        XCTAssertEqual(DeepSeatsCore.emptyNote(friendsCount: 0), .noFriends)
        XCTAssertEqual(DeepSeatsCore.emptyNote(friendsCount: 4), .allDeep)
    }
}
