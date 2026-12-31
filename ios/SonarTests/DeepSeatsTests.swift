import XCTest
@testable import Sonar

/// Места в Sonar Deep на iPhone — те же правила, что ПК `deep-seats.test.ts`.
final class DeepSeatsTests: XCTestCase {
    private func decode(_ json: String) throws -> DeepSubscriptionState {
        try JSONDecoder().decode(DeepSubscriptionState.self, from: Data(json.utf8))
    }

    func testPlanScheduleSeparatesCurrentEchoFromRemainingPingAndLegacyTotal() throws {
        let state = try decode(#"{"deep":true,"plan":"echo","via":"own","ends_at":1803628800000,"plan_ends_at":1802592000000,"subscription_ends_at":1803628800000,"next_plan":"ping","next_plan_starts_at":1802592000000}"#)
        let timeline = DeepSeatsCore.timeline(state)
        XCTAssertEqual(timeline.planEndsAt, 1_802_592_000_000)
        XCTAssertEqual(timeline.totalEndsAt, 1_803_628_800_000)
        XCTAssertEqual(timeline.nextPlan, "ping")
        XCTAssertEqual(timeline.nextStartsAt, timeline.planEndsAt)

        let legacy = try decode(#"{"deep":true,"plan":"echo","ends_at":1803628800000}"#)
        XCTAssertNil(DeepSeatsCore.timeline(legacy).planEndsAt)
        XCTAssertEqual(DeepSeatsCore.timeline(legacy).totalEndsAt, timeline.totalEndsAt)
        XCTAssertNil(DeepSeatsCore.timeline(legacy).nextPlan)

        // A seat that has no future entitlement must not promise a lower tier.
        let seat = try decode(#"{"deep":true,"plan":"echo","via":"seat","ends_at":1802592000000,"plan_ends_at":1802592000000,"subscription_ends_at":1802592000000,"next_plan":"ping","next_plan_starts_at":1802592000000}"#)
        XCTAssertNil(DeepSeatsCore.timeline(seat).nextPlan)
        XCTAssertEqual(DeepSeatsCore.timeline(seat).planEndsAt, DeepSeatsCore.timeline(seat).totalEndsAt)
        let hostile = try decode(#"{"deep":true,"plan":"echo","via":"seat","ends_at":1803628800000,"plan_ends_at":1802592000000,"subscription_ends_at":1803628800000,"next_plan":"ping","next_plan_starts_at":1802592000000}"#)
        XCTAssertNil(DeepSeatsCore.timeline(hostile).nextPlan)
        XCTAssertEqual(DeepSeatsCore.timeline(hostile).totalEndsAt, DeepSeatsCore.timeline(hostile).planEndsAt)
        let oldSeat = try decode(#"{"deep":true,"plan":"echo","via":"seat","ends_at":1803628800000}"#)
        XCTAssertNil(DeepSeatsCore.timeline(oldSeat).totalEndsAt)
        let unknown = try decode(#"{"deep":true,"plan":"echo","ends_at":1803628800000,"plan_ends_at":1802592000000,"subscription_ends_at":1803628800000,"next_plan":"ping","next_plan_starts_at":1802592000000}"#)
        XCTAssertNil(DeepSeatsCore.timeline(unknown).nextPlan)
        let malformed = try decode(#"{"deep":true,"plan":"echo","ends_at":1802592000000,"plan_ends_at":1803628800000,"next_plan":"ping","next_plan_starts_at":1802592000000}"#)
        XCTAssertNil(DeepSeatsCore.timeline(malformed).planEndsAt)
        XCTAssertNil(DeepSeatsCore.timeline(malformed).nextPlan)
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
