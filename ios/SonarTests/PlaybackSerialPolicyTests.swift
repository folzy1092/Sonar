import XCTest
@testable import Sonar

final class PlaybackSerialPolicyTests: XCTestCase {
    func testModeIsExplicitAndRoomTimingIsUntouched() {
        XCTAssertFalse(PlaybackSerialPolicy.atBoundary(requested: false, inRoom: false))
        XCTAssertFalse(PlaybackSerialPolicy.atBoundary(requested: false, inRoom: true))
        XCTAssertFalse(PlaybackSerialPolicy.atBoundary(requested: true, inRoom: true))
        XCTAssertTrue(PlaybackSerialPolicy.atBoundary(requested: true, inRoom: false))
    }

    func testRequestImmediatelyFencesNewAdmissionsAndDisableWaitsForBoundary() {
        XCTAssertFalse(PlaybackSerialPolicy.blocksNewAdmission(active: false, requested: false))
        XCTAssertTrue(PlaybackSerialPolicy.blocksNewAdmission(active: false, requested: true))
        XCTAssertTrue(PlaybackSerialPolicy.blocksNewAdmission(active: true, requested: false))
        XCTAssertTrue(PlaybackSerialPolicy.blocksNewAdmission(active: true, requested: true))
    }

    func testStrictModeSuppressesBothTransitionPathsWithoutChangingRequestedValues() {
        for gapless in [true, false] {
            for overlap in [0.0, 4.0, 12.0] {
                XCTAssertFalse(PlaybackSerialPolicy.gapless(requested: gapless, serial: true))
                XCTAssertEqual(PlaybackSerialPolicy.overlap(requested: overlap, serial: true), 0)
                XCTAssertEqual(PlaybackSerialPolicy.gapless(requested: gapless, serial: false), gapless)
                XCTAssertEqual(PlaybackSerialPolicy.overlap(requested: overlap, serial: false), overlap)
            }
        }
    }
}
