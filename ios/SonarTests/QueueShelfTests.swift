import Foundation
import XCTest
@testable import Sonar

final class QueueShelfTests: XCTestCase {
    private func snapshot() -> PlaybackSnapshot {
        let rows = ["sc:a", "sc:b", "sc:a", "sc:z"].map {
            Track(ref: $0, title: $0, artist: "A", artists: [], album: nil, durationMs: 90_000,
                  coverURL: "https://example.invalid/image?token=temp", url: "https://example.invalid/stream",
                  explicit: false, available: true)
        }
        return PlaybackSnapshot(tracks: rows, order: [3, 2, 1, 0], pos: 1, position: 41.25, context: "Альбом",
                                shuffle: true, repeatMode: .all, autoRefs: [], autoIndices: [0],
                                origin: .album("scalb:a", count: 4), marks: .init(manual: [1], pinned: [0,1]))
    }

    @MainActor func testTwoQueuesRoundTripDuplicatePositionAndDelete() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let scope = QueueShelf.Scope(owner: root, account: "a")
        let store = QueueShelf()
        let first = try await store.remember(snapshot(), name: " ../Ночь ", in: scope)
        XCTAssertEqual(first.name, "../Ночь")
        var other = snapshot()
        other.pos = 3
        other.position = 12
        let second = try await store.remember(other, name: "День", in: scope)
        let cold = QueueShelf()
        let entries = try await cold.labels(scope)
        XCTAssertEqual(Set(entries), [first, second])
        let saved = try await cold.recall(first, in: scope)
        XCTAssertEqual(saved.order, [3, 2, 1, 0])
        XCTAssertEqual(saved.pos, 1)
        XCTAssertEqual(saved.position, 41.25)
        XCTAssertEqual(saved.origin?.albumRow(saved.order[saved.pos])?.number, 3)
        XCTAssertEqual(saved.context, "Альбом")
        XCTAssertTrue(saved.shuffle)
        XCTAssertEqual(saved.repeatMode, .all)
        XCTAssertEqual(saved.automatic, [0])
        XCTAssertEqual(saved.marks, snapshot().marks)
        XCTAssertTrue(saved.tracks.allSatisfy { $0.url == nil && $0.coverURL?.contains("token") != true })
        let wrong = try? await cold.recall(first, in: .init(owner: root, account: "b"))
        XCTAssertNil(wrong)
        let otherServer = QueueShelf.Scope(owner: root.appendingPathComponent("another"), account: "a")
        let none = try await cold.labels(otherServer)
        XCTAssertEqual(none, [])
        try await cold.forget(first, in: scope)
        let left = try await store.labels(scope)
        XCTAssertEqual(left, [second])
        let remaining = try await store.recall(second, in: scope)
        XCTAssertEqual(remaining.position, 12)
        XCTAssertEqual(remaining.pos, 3)
    }

    func testOfflineChoosesNearestAndDoesNotBorrowPosition() throws {
        let saved = snapshot()
        let gone = QueueShelf.restorable(saved, offline: false) { _ in false }
        XCTAssertNil(gone)
        let local = try XCTUnwrap(QueueShelf.restorable(saved, offline: true) { $0.ref != "sc:a" })
        XCTAssertEqual(local.current?.ref, "sc:b")
        XCTAssertEqual(local.origin?.albumRow(local.order[local.pos])?.number, 2)
        XCTAssertEqual(local.position, 0)
        XCTAssertTrue(local.automatic.isEmpty)
        XCTAssertEqual(local.marks, .init(manual: [0], pinned: [0]))
        let same = try XCTUnwrap(QueueShelf.restorable(saved, offline: true) { $0.ref == "sc:a" })
        XCTAssertEqual(same.order, [1, 0])
        XCTAssertEqual(same.pos, 0)
        XCTAssertEqual(same.position, 41.25)
        XCTAssertEqual(same.automatic, [0])
        XCTAssertEqual(same.marks, .init(pinned: [0]))
    }

    @MainActor func testDamagedPrivateOrExcessiveQueueCannotReplaceAnother() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let scope = QueueShelf.Scope(owner: root, account: "a")
        let store = QueueShelf()
        let before = try await store.remember(snapshot(), name: "A", in: scope)
        for name in ["", "  ", " a ", String(repeating: "ш", count: 81)] {
            let result = try? await store.remember(snapshot(), name: name, in: scope)
            XCTAssertNil(result)
        }
        var bad = snapshot()
        bad.privacy = PlaybackPrivacy(nil)
        let hidden = try? await store.remember(bad, name: "hidden", in: scope)
        XCTAssertNil(hidden)
        bad = snapshot()
        bad.tracks = Array(repeating: bad.tracks[0], count: 2001)
        bad.order = Array(bad.tracks.indices)
        let oversized = try? await store.remember(bad, name: "long", in: scope)
        XCTAssertNil(oversized)
        let broken = try await store.remember(snapshot(), name: "B", in: scope)
        let file = scope.directory.appendingPathComponent(broken.id.uuidString + ".queue")
        var data = try Data(contentsOf: file)
        data.removeLast(3)
        try data.write(to: file)
        let loaded = try? await store.recall(broken, in: scope)
        XCTAssertNil(loaded)
        try await store.forget(broken, in: scope)
        let list = try await store.labels(scope)
        XCTAssertEqual(list, [before])
    }
}
