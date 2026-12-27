import Foundation
import XCTest
@testable import Sonar

final class QueuePlanTests: XCTestCase {
    private func track(_ ref: String, _ album: String? = nil) -> Track {
        Track(ref: ref, title: ref, artist: "a", artists: [], album: album.map { .init(ref: $0, title: "a") },
              durationMs: 300000, coverURL: nil, url: nil, explicit: false, available: true)
    }

    func testAlbumManualAndRepeat() {
        let tracks = [track("a", "1"), track("a", "1"), track("manual"), track("b", "1"), track("c", "2"), track("d", "1")]
        func slot(_ place: QueuePlan.Placement, pos: Int = 0, auto: Set<Int> = []) -> Int? {
            QueuePlan.slot(place, tracks: tracks, order: pos == 0 ? [1,2,0,3,4,5] : [5,4,3,2,0,1], pos: pos,
                           hold: false, origin: nil, manual: [2], automatic: auto)
        }
        XCTAssertEqual(slot(.album), 4)
        XCTAssertEqual(slot(.manual), 2)
        XCTAssertEqual(slot(.album, auto: [3]), 3)
        XCTAssertEqual(slot(.album, pos: 4), 6)
        XCTAssertNil(slot(.manual, pos: 4))
        XCTAssertEqual(QueueMath.nextPos(5, length: 7, repeat: .all, manual: false), 6)
        XCTAssertEqual(QueueMath.nextPos(5, length: 7, repeat: .one, manual: false), 5)
        XCTAssertEqual(QueueMath.nextPos(5, length: 7, repeat: .one, manual: true), 6)
        XCTAssertEqual(QueueMath.nextPos(6, length: 7, repeat: .all, manual: false), 0)
    }

    func testLateAppendAndSecondDeckDoNotCaptureNewSlot() {
        let tracks = [track("a"), track("a"), track("b"), track("c")]
        for length in 2...4 {
            for place in [QueuePlan.Placement.next, .album] {
                let slot = QueuePlan.slot(place, tracks: tracks, order: Array(0..<length), pos: 0, hold: true,
                                          origin: .album("scalb:7", count: 2), manual: [], automatic: [])
                XCTAssertEqual(slot, 2)
            }
        }
    }

    func testPinnedOrderMatchesDesktopAndKeepsOccurrencesAtScale() throws {
        let refs = ["sc:123", "ym:55", "ym:55", "sc:123", "local:тест", "yt:w", "sc:3", "sc:4"]
        XCTAssertEqual(QueuePlan.ranks(refs), [3042553318,2991680902,3008458521,3059330937,4175759780,2607312744,511077075,2864746350])
        let order = [1,0,3,4,2,5,6,7]
        let pins: Set<Int> = [2,3]
        let shuffled = try XCTUnwrap(QueuePlan.arranged(order, pos: 0, hold: false, pins: pins, refs: refs, shuffle: true))
        XCTAssertEqual(shuffled, [1,3,2,6,5,7,0,4])
        XCTAssertEqual(QueuePlan.arranged(shuffled, pos: 0, hold: false, pins: pins, refs: refs, shuffle: false), [0,1,3,2,4,5,6,7])
        let long = refs + (8..<2000).map { "sc:\($0 % 7)" }
        let rows = [4,1,0,3,2,5,6,7] + Array(8..<long.count)
        let full = try XCTUnwrap(QueuePlan.arranged(rows, pos: 1, hold: true, pins: pins, refs: long, shuffle: true))
        XCTAssertEqual(Array(full.prefix(5)), [4,1,0,3,2])
        XCTAssertEqual(full.sorted(), Array(long.indices))
        XCTAssertEqual(full, QueuePlan.arranged(full, pos: 1, hold: true, pins: pins, refs: long, shuffle: true))
        let short = try XCTUnwrap(QueuePlan.arranged(Array(rows.prefix(76)), pos: 1, hold: true, pins: pins,
                                                       refs: Array(long.prefix(76)), shuffle: true))
        XCTAssertEqual(short, full.filter { $0 < 76 })
    }
}
