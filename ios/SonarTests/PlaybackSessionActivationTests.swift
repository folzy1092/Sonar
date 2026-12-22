import XCTest
@testable import Sonar

final class PlaybackSessionActivationTests: XCTestCase {
    func testFailedActivationRetriesOnceAndInvalidationNeverStartsPlayback() async {
        await MainActor.run {
            enum Denied: Error { case busy }
            let state = PlaybackSessionActivation()
            var calls = 0
            let activate: () throws -> Void = {
                calls += 1
                if calls == 1 { throw Denied.busy }
            }
            guard case .failed(.activation, _) = state.prepare(category: {}, activate: activate) else {
                return XCTFail("First activation was rejected")
            }
            guard case .ready = state.prepare(category: {}, activate: activate) else {
                return XCTFail("Explicit retry must call the platform again")
            }
            guard case .cached = state.prepare(category: {}, activate: activate) else {
                return XCTFail("A confirmed active session should not be reconfigured for every track")
            }
            state.beganInterruption()
            guard case .invalidated = state.prepare(category: {}, activate: activate) else {
                return XCTFail("An in-flight automatic load must not activate during an interruption")
            }
            state.endedInterruption()
            state.invalidate() // media services reset also carries no playback intent
            XCTAssertEqual(calls, 2, "Interruption/reset invalidates only; it is not permission to play")
            guard case .failed(.category, _) = state.prepare(category: { throw Denied.busy }, activate: activate) else {
                return XCTFail("Do not treat a failed category change as ready")
            }
            XCTAssertEqual(calls, 2)
            guard case .ready = state.prepare(category: {}, activate: activate) else {
                return XCTFail("Next permitted play reconfigures and reactivates the session")
            }
            XCTAssertEqual(calls, 3)
        }
    }
}
