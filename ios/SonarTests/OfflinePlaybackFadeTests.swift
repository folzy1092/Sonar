import XCTest
@testable import Sonar

@MainActor
final class OfflinePlaybackFadeTests: XCTestCase {
    func testNaturalEndHoldBelongsToExactItemAndLoadGeneration() {
        let a = NSObject(), b = NSObject()
        let stop = OfflineQueue.StopOwner(generation: 17, item: ObjectIdentifier(a))
        XCTAssertTrue(stop.owns(generation: 17, item: a))
        XCTAssertFalse(stop.owns(generation: 17, item: b))
        XCTAssertFalse(stop.owns(generation: 18, item: a), "новая загрузка той же записи не наследует запрет")
    }

    func testOwnedTrackFadesToZeroThenPausesOnce() async {
        var gains = [Float](), waits = 0, pauses = 0
        await OfflineQueue.fade(
            while: { true }, setGain: { gains.append($0) },
            finish: {
                XCTAssertEqual(waits, OfflineQueue.fadeSteps)
                pauses += 1
            },
            wait: { waits += 1 }
        )
        XCTAssertEqual(gains, (0..<OfflineQueue.fadeSteps).reversed().map { Float($0) / Float(OfflineQueue.fadeSteps) })
        XCTAssertEqual(pauses, 1)
    }

    func testNextBeforeStartOrAtAnyWaitNeverTouchesOrPausesReplacement() async {
        for replacedAt in 0...OfflineQueue.fadeSteps {
            var ownsItem = replacedAt != 0, waits = 0, gains = 0, paused = false
            await OfflineQueue.fade(
                while: { ownsItem }, setGain: { _ in
                    XCTAssertTrue(ownsItem)
                    gains += 1
                },
                finish: { paused = true },
                wait: {
                    waits += 1
                    if waits == replacedAt { ownsItem = false }
                }
            )
            XCTAssertEqual(gains, replacedAt, "смена на шаге \(replacedAt)")
            XCTAssertFalse(paused, "смена на шаге \(replacedAt)")
        }
    }

    func testLeavingOfflineEvenAtLastWaitCancelsPendingPause() async {
        var gains = 0, paused = false
        let fade = Task {
            await OfflineQueue.fade(
                while: { true }, setGain: { _ in gains += 1 }, finish: { paused = true },
                wait: {
                    if gains == OfflineQueue.fadeSteps { withUnsafeCurrentTask { $0?.cancel() } }
                }
            )
        }
        await fade.value
        XCTAssertEqual(gains, OfflineQueue.fadeSteps)
        XCTAssertFalse(paused)
    }
}
