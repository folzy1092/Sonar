import Foundation
import XCTest
@testable import Sonar

final class LaunchTelemetryTests: XCTestCase {
    private typealias LT = LaunchTelemetry
    private let now: Int64 = 2_000_000_000_000
    private let installation = "00000000-0000-4000-8000-000000000001"
    private let observation = "00000000-0000-4000-8000-000000000002"
    private let eventID = "00000000-0000-4000-8000-000000000003"

    private func event(id: String? = nil, kind: LT.Kind = .start, time: Int64? = nil, started: Int64? = nil,
                       version: String = "1.0.1", build: String = "1442", category: LT.Category? = nil,
                       fingerprint: String? = nil) -> LT.Event {
        LT.Event(event_id: id ?? eventID, observation_id: observation, installation_id: installation,
                 kind: kind, occurred_at: time ?? now, observation_started_at: started ?? time ?? now, platform: "ios", app_version: version,
                 build_id: build, channel: .release, os_major: 18, device_family: .iphone,
                 category: category, fingerprint: fingerprint)
    }

    func testEventsFollowServerSchema() {
        XCTAssertTrue(event().valid(now: now))
        XCTAssertFalse(event(version: "1").valid(now: now))
        XCTAssertFalse(event(version: "1.2.3.4.5").valid(now: now))
        XCTAssertFalse(event(version: "1234567890.2").valid(now: now))
        XCTAssertFalse(event(build: "1a").valid(now: now))
        XCTAssertFalse(event(id: "AAAAAAAA-0000-4000-8000-000000000003").valid(now: now))
        XCTAssertFalse(event(time: now - LT.maxAge - 1).valid(now: now))
        XCTAssertFalse(event(time: now + LT.maxFuture + 1).valid(now: now))
        XCTAssertFalse(event(kind: .crash).valid(now: now))
        XCTAssertFalse(event(kind: .start, category: .fatal).valid(now: now))
        XCTAssertTrue(event(kind: .crash, category: .fatal, fingerprint: String(repeating: "a", count: 64)).valid(now: now))
    }

    func testObservationStartAndDelayedOutcomes() {
        let crashArgs = String(repeating: "a", count: 64)
        XCTAssertTrue(event(kind: .start, started: now).valid(now: now))
        XCTAssertFalse(event(kind: .start, started: now - 1).valid(now: now))
        XCTAssertTrue(event(kind: .clean, started: now - LT.maxDuration).valid(now: now))
        XCTAssertTrue(event(kind: .crash, started: now - LT.maxDuration, category: .fatal,
                            fingerprint: crashArgs).valid(now: now))
        XCTAssertFalse(event(kind: .clean, started: now - LT.maxDuration - 1).valid(now: now))
        XCTAssertFalse(event(kind: .clean, started: now + 1).valid(now: now))
        // Время исхода входит в срок доставки, хотя сам запуск был старше 14 суток.
        XCTAssertTrue(event(kind: .clean, time: now - LT.maxAge + 1,
                            started: now - LT.maxAge - LT.maxDuration + 1).valid(now: now))
        XCTAssertFalse(event(kind: .clean, started: Int64.min).valid(now: now))
    }

    func testPseudonymRotatesByBuildAndTime() {
        var queue = LT.Queue.restore(nil, consent: true, now: now)
        let first = queue.identity(for: "1442", consent: true, now: now) { self.installation }
        XCTAssertEqual(first?.installation_id, installation)
        XCTAssertEqual(queue.identity(for: "1442", consent: true, now: now + 100) { self.observation }, first)
        XCTAssertEqual(queue.identity(for: "1443", consent: true, now: now + 100) { self.observation }?.installation_id, observation)
        XCTAssertEqual(queue.identity(for: "1443", consent: true, now: now + LT.maxAge + 101) { self.installation }?.installation_id, installation)
    }

    func testConsentAndOffline() throws {
        var queue = LT.Queue.restore(nil, consent: true, now: now)
        XCTAssertNotNil(queue.identity(for: "1442", consent: true, now: now) { self.installation })
        XCTAssertTrue(queue.append(event(), consent: true, now: now))
        XCTAssertNil(queue.batch(consent: false, online: true, now: now))
        XCTAssertNil(queue.batch(consent: true, online: false, now: now))
        XCTAssertEqual(queue.batch(consent: true, online: true, now: now)?.events.count, 1)
        let saved = try JSONEncoder().encode(queue)
        let restored = LT.Queue.restore(saved, consent: true, now: now)
        XCTAssertEqual(restored.events.count, 1)
        let refused = LT.Queue.restore(saved, consent: false, now: now)
        XCTAssertTrue(refused.events.isEmpty)
        XCTAssertNil(refused.identity)
        queue.clear()
        XCTAssertTrue(queue.events.isEmpty)
        XCTAssertNil(queue.identity)
    }

    func testAcknowledgementOnlyRemovesConfirmedEvents() {
        var queue = LT.Queue.restore(nil, consent: true, now: now)
        XCTAssertTrue(queue.append(event(), consent: true, now: now))
        XCTAssertFalse(queue.append(event(), consent: true, now: now))
        let later = "00000000-0000-4000-8000-000000000004"
        XCTAssertTrue(queue.append(event(id: later), consent: true, now: now))
        queue.acknowledge([eventID])
        XCTAssertEqual(queue.events.map(\.event_id), [later])
    }

    func testQueueIsBoundedAndOldEventsAreDropped() throws {
        var queue = LT.Queue.restore(nil, consent: true, now: now)
        for _ in 0..<120 {
            XCTAssertTrue(queue.append(event(id: UUID().uuidString.lowercased()), consent: true, now: now))
        }
        XCTAssertEqual(queue.events.count, LT.maxEvents)
        XCTAssertEqual(queue.batch(consent: true, online: true, now: now)?.events.count, 50)
        let saved = try JSONEncoder().encode(queue)
        XCTAssertTrue(LT.Queue.restore(saved, consent: true, now: now + LT.maxAge + 1).events.isEmpty)
        XCTAssertTrue(LT.Queue.restore(Data(repeating: 0, count: LT.maxStoredBytes + 1), consent: true, now: now).events.isEmpty)
    }

    func testWireContainsNoLogOrUserInformation() throws {
        var queue = LT.Queue.restore(nil, consent: true, now: now)
        XCTAssertTrue(queue.append(event(), consent: true, now: now))
        let data = try JSONEncoder().encode(XCTUnwrap(queue.batch(consent: true, online: true, now: now)))
        let object = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
        let events = try XCTUnwrap(object["events"] as? [[String: Any]])
        XCTAssertEqual(Set(events[0].keys), Set(["event_id", "observation_id", "installation_id", "kind", "occurred_at",
                                               "observation_started_at", "platform", "app_version", "build_id", "channel", "os_major", "device_family"]))
    }
}
