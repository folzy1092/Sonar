import Foundation
import XCTest
@testable import Sonar

final class QueueOccurrenceTests: XCTestCase {
    @MainActor
    func testQueueTimeKeepsRepeatsAndAppliesOneTransitionPerPair() async {
        XCTAssertEqual(QueueTime.estimate([120, 120, 60], rate: 2, overlap: 6), .estimate(seconds: 138, rate: 2))
        let plan = QueueTime.estimate([120, 60], rate: 2, overlap: 6, entry: (94, 10))
        XCTAssertEqual(plan, .estimate(seconds: 72, rate: 2))
        XCTAssertTrue(plan.label(at: 60).contains("0:42"))
        XCTAssertTrue(plan.label(at: 360).contains("0:00"))
        XCTAssertEqual(QueueTime.estimate([120, 0], rate: 1, overlap: 0), .unknown)
        XCTAssertEqual(QueueTime.estimate([120], rate: .nan, overlap: 0), .unknown)
        XCTAssertNotEqual(QueueTime.unbounded.label(at: 0), QueueTime.unknown.label(at: 0))
    }

    func testBatchMoveAndUndoAfterCurrentChanges() throws {
        let edit = try XCTUnwrap(QueueBatchEdit(queue: 5, order: [0,1,2,3,4,5], pos: 0, hold: false,
                                               selected: [4,1], action: .before(5)))
        XCTAssertEqual(edit.updated, [0,2,3,1,4,5])
        XCTAssertEqual(edit.undo(queue: 5, order: edit.updated, pos: 1, hold: false) { _ in true }, [0,2,1,3,4,5])
        XCTAssertNil(edit.undo(queue: 6, order: edit.updated, pos: 1, hold: false) { _ in true })
    }

    func testClearHoldsIncomingDeckAndSkipsUnavailableDuringUndo() throws {
        let edit = try XCTUnwrap(QueueBatchEdit(queue: 1, order: [0,1,2,3,4], pos: 0, hold: true,
                                               selected: [2,3,4], action: .remove))
        XCTAssertEqual(edit.updated, [0,1])
        XCTAssertEqual(edit.undo(queue: 1, order: [0,1,5], pos: 1, hold: false) { $0 != 3 }, [0,1,2,4,5])
        XCTAssertNil(QueueBatchEdit(queue: 1, order: [0,1,2], pos: 0, hold: true, selected: [1,2], action: .remove))
    }

    func testAutoThenManualCopyAsNextAndDisable() {
        // X в хвосте пришёл от подбора. Тот же X человек попросил следующим.
        let refs = ["a", "x", "x"]
        let order = QueueMath.enqueue(order: [0, 1], pos: 0, newIndex: 2, next: true)
        XCTAssertEqual(order, [0, 2, 1])
        XCTAssertEqual(QueueAutoplay.withoutUpcoming(order, pos: 0, automatic: [1]), [0, 2])
        XCTAssertEqual(QueueAutoplay.withoutUpcoming([0, 1, 2], pos: 1, automatic: [1]), [0, 1, 2])
        XCTAssertEqual(QueueAutoplay.unambiguous(refs: refs, legacy: ["x"]), [])
    }

    func testTenThousandQueueSequences() {
        for seed in 0..<10_000 {
            if let failure = QueueOccurrenceModel.run(seed) {
                XCTFail(failure)
                return
            }
        }
    }
}

/// Эталон хранит происхождение в самой строке. В плеере оно хранится отдельно
/// от списка и меняющегося порядка. При ошибке достаточно повторить один seed.
enum QueueOccurrenceModel {
    private struct Row {
        let id: Int
        let automatic: Bool
    }

    static func run(_ seed: Int) -> String? {
        var state = UInt64(seed)
        func draw(_ upper: Int) -> Int {
            state = state &* 6_364_136_223_846_793_005 &+ 1
            return Int((state >> 32) % UInt64(upper))
        }
        var order = [0, 2, 1]
        var pos = 0
        var marked: Set<Int> = [1]
        var expected = [
            Row(id: 0, automatic: false), Row(id: 2, automatic: false), Row(id: 1, automatic: true),
        ]
        var current = 0
        for step in 0..<24 {
            let command = draw(10)
            let offset = draw(max(1, expected.count - current - 1))
            let at = current + 1 + offset
            switch command {
            case 0...2:
                let next = command == 1
                let row = Row(id: step + 3, automatic: command == 0)
                order = QueueMath.enqueue(order: order, pos: pos, newIndex: row.id, next: next)
                if row.automatic { marked.insert(row.id) }
                expected.insert(row, at: next ? current + 1 : expected.count)
            case 3:
                order = QueueMath.removeUpcoming(order: order, pos: pos, offset: offset)
                if at < expected.count { expected.remove(at: at) }
            case 4, 5:
                let end = command == 5
                order = QueueMath.moveUpcoming(order: order, pos: pos, offset: offset, toEnd: end)
                if at < expected.count {
                    let row = expected.remove(at: at)
                    expected.insert(row, at: end ? expected.count : current + 1)
                }
            case 6:
                order = QueueAutoplay.withoutUpcoming(order, pos: pos, automatic: marked)
                marked.formIntersection(order)
                expected = expected.enumerated().compactMap { i, row in
                    i <= current || !row.automatic ? row : nil
                }
            case 7:
                pos = QueueMath.nextPos(pos, length: order.count, repeat: .all, manual: true) ?? -1
                current = (current + 1) % expected.count
            case 8:
                pos = QueueMath.prevPos(pos, length: order.count, repeat: .off)
                current = max(0, current - 1)
            default:
                // Повторяемая перестановка и возврат исходного порядка.
                let perm = QueueMath.makeOrder(length: order.count, current: pos, shuffle: true,
                                               random: { Double(draw(1_000_000)) / 1_000_000 })
                let owner = expected[current].id
                order = perm.map { order[$0] }
                expected = perm.map { expected[$0] }
                current = 0
                pos = 0
                if draw(2) == 0, let plain = QueueMath.toggledOrder(order, pos: pos, shuffle: false) {
                    order = plain.order
                    pos = plain.pos
                    expected.sort { $0.id < $1.id }
                    current = expected.firstIndex { $0.id == owner } ?? -1
                }
                if !order.indices.contains(pos) || order[pos] != owner {
                    return "seed=\(seed), step=\(step): перестановка изменила текущий трек"
                }
            }
            let upcoming = order.dropFirst(pos + 1)
            let tail = expected.dropFirst(current + 1).reversed().prefix { $0.automatic }.count
            guard pos == current, pos >= 0, order == expected.map(\.id),
                  order.map(marked.contains) == expected.map(\.automatic),
                  QueueAutoplay.tailStart(upcoming, automatic: marked) == upcoming.count - tail else {
                return "seed=\(seed), step=\(step), command=\(command): порядок или метка автоплея"
            }
        }
        return nil
    }
}
