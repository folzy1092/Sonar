import Foundation
import Observation
import XCTest
@testable import Sonar

final class PlayerScrubReadoutTests: XCTestCase {
    private final class ChangeCount: @unchecked Sendable {
        private let lock = NSLock()
        private var value = 0
        func fire() { lock.withLock { value += 1 } }
        var count: Int { lock.withLock { value } }
    }

    @MainActor
    func testParentObservesGestureEdgesWithoutObservingEveryPreview() async {
        let readout = PlayerScrubReadout()
        var parentChanges = 0, timelineChanges = 0
        let samples: [Double?] = [nil] + (0 ..< 120).map { Double($0) / 4 } + [nil, nil]
        // Повторное наблюдение моделирует новую подписку SwiftUI после каждого изменения.
        for position in samples {
            let parent = ChangeCount(), timeline = ChangeCount()
            let expectedParent = readout.active != (position != nil)
            let expectedTimeline = readout.position != position
            withObservationTracking { _ = readout.active } onChange: { parent.fire() }
            withObservationTracking { _ = readout.position } onChange: { timeline.fire() }
            readout.update(position)
            XCTAssertEqual(parent.count, expectedParent ? 1 : 0)
            XCTAssertEqual(timeline.count, expectedTimeline ? 1 : 0)
            parentChanges += parent.count
            timelineChanges += timeline.count
            XCTAssertEqual(readout.position, position)
            XCTAssertEqual(readout.active, position != nil)
        }
        XCTAssertEqual(parentChanges, 2, "весь плеер получает только начало и конец перемотки")
        XCTAssertEqual(timelineChanges, 121, "полоса и время получают все 120 значений и очистку")
        XCTAssertFalse(readout.active)
        XCTAssertNil(readout.position)
    }
}
