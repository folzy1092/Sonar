import XCTest
@testable import Sonar

final class PlaybackNaturalEndGateTests: XCTestCase {
    func testPauseThenNativeEndDoesNotAuthorizeNextOrRepeat() {
        var gate = PlaybackNaturalEndGate()
        XCTAssertEqual(gate.receive(generation: 8, autoplay: false, interrupted: false, offline: false), .park)
        XCTAssertEqual(gate.receive(generation: 8, autoplay: true, interrupted: false, offline: false), .duplicate)
        XCTAssertTrue(gate.take(8))
        XCTAssertFalse(gate.take(8))
    }
    func testInterruptedOrOfflineEndAndSeekReplacement() {
        var gate = PlaybackNaturalEndGate()
        XCTAssertEqual(gate.receive(generation: 8, autoplay: true, interrupted: true, offline: true), .offline)
        XCTAssertFalse(gate.take(8))
        XCTAssertEqual(gate.receive(generation: 8, autoplay: true, interrupted: true, offline: false), .park)
        gate.didSeek(generation: 8, autoplay: false)
        XCTAssertEqual(gate.receive(generation: 8, autoplay: false, interrupted: false, offline: false), .parkAtSeek)
        XCTAssertFalse(gate.take(8), "Play after an explicit seek must reload A, not jump to B")
        gate.clear()
        XCTAssertFalse(gate.take(8))
        XCTAssertEqual(gate.receive(generation: 8, autoplay: false, interrupted: false, offline: false), .park)
        XCTAssertFalse(gate.take(9))
        XCTAssertEqual(gate.receive(generation: 9, autoplay: true, interrupted: false, offline: false), .proceed)
    }
}
