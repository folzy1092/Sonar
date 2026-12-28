import XCTest
@testable import Sonar

// Настройки сведения — порт `settings.test.ts`, менять — в обоих местах.

final class BlendSettingsTests: XCTestCase {
    func testKindPreservesAutomaticParameters() {
        var expected = BlendSettings.defaults
        expected.type = .bass
        XCTAssertEqual(BlendPrefs.blendSettings(type: "bass"), expected)
        XCTAssertEqual(BlendPrefs.blendSettings(type: "wobble"), BlendSettings.defaults)
    }

    func testModeReadFromBlendAndCrossfade() {
        XCTAssertEqual(BlendPrefs.transitionMode(blend: false, crossfadeSec: 0), .normal)
        XCTAssertEqual(BlendPrefs.transitionMode(blend: false, crossfadeSec: 6), .crossfade)
        XCTAssertEqual(BlendPrefs.transitionMode(blend: true, crossfadeSec: 0), .blend)
        XCTAssertEqual(BlendPrefs.transitionMode(blend: true, crossfadeSec: 4), .blend)
    }

    func testBlendKeepsSafetyCrossfade() {
        let a = BlendPrefs.applyMode(.blend, crossfadeSec: 4)
        XCTAssertTrue(a.blend)
        XCTAssertEqual(a.crossfade, 4)
        let b = BlendPrefs.applyMode(.blend, crossfadeSec: 0)
        XCTAssertTrue(b.blend)
        XCTAssertEqual(b.crossfade, 0)
    }

    func testCrossfadeWithoutLengthTakesSixSeconds() {
        let a = BlendPrefs.applyMode(.crossfade, crossfadeSec: 0)
        XCTAssertFalse(a.blend)
        XCTAssertEqual(a.crossfade, 6)
        let b = BlendPrefs.applyMode(.crossfade, crossfadeSec: 9)
        XCTAssertFalse(b.blend)
        XCTAssertEqual(b.crossfade, 9)
    }

    func testNormalTurnsBothOff() {
        let r = BlendPrefs.applyMode(.normal, crossfadeSec: 9)
        XCTAssertFalse(r.blend)
        XCTAssertEqual(r.crossfade, 0)
    }

    func testModeRoundTrips() {
        for mode in TransitionMode.allCases {
            let r = BlendPrefs.applyMode(mode, crossfadeSec: 0)
            XCTAssertEqual(BlendPrefs.transitionMode(blend: r.blend, crossfadeSec: r.crossfade), mode)
        }
    }
}
