import Foundation
import XCTest
@testable import Sonar

final class PlaylistAccessTests: XCTestCase {
    @MainActor
    func testTappingVisibleRepeatUsesItsOwnQueuePosition() throws {
        let same = makeTrack("sc:12", "Группа", title: "Повтор")
        let other = makeTrack("sc:13", "Группа", title: "Другой")
        let rows = PlaylistRows([other, same, other, same, same], allowed: [0, 1, 2, 3]) { $0.ref == same.ref }
        XCTAssertEqual(rows.visible.map(\.index), [1, 3, 4])
        XCTAssertEqual(rows.playable, [same, same])
        XCTAssertEqual(rows.position(of: rows.visible[1]), 1)
        XCTAssertNil(rows.position(of: rows.visible[2]))
        XCTAssertNil(rows.position(of: PlaylistSpot(index: 3, track: other)))
    }

    func testStoredOrderPrecedesFiltering() throws {
        let file = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
            .appendingPathComponent("../../docs/fixtures/playlist-access.tsv")
        let cases = try String(contentsOf: file, encoding: .utf8).split(separator: "\n").filter { !$0.hasPrefix("#") }
        XCTAssertGreaterThanOrEqual(cases.count, 17)
        func ids(_ field: Substring) -> [String] {
            field == "-" ? [] : field.split(separator: ",").map { "row-" + String($0) }
        }
        for line in cases {
            let fields = line.split(separator: "\t")
            let gone = Set(ids(fields[2]))
            let count = try XCTUnwrap(Int(fields[1]))
            let saved = (0..<count).map { "row-" + String($0 + 1) }.filter { !gone.contains($0) }
            let limit: Int? = fields[0] == "free" ? 500 : fields[0] == "deep" ? 2000 : nil
            let access = PlaylistAccess(ids: saved, limit: limit)
            XCTAssertEqual(ids(fields[3]).filter(access.allows), ids(fields[4]), String(line))
            XCTAssertEqual(saved.filter(access.allows).count, Int(fields[5]), String(line))
            XCTAssertEqual(access.remaining, Int(fields[6]), String(line))
        }
    }
}

@MainActor
final class PlaylistOccurrenceTests: XCTestCase {
    private func tracks(_ count: Int) -> [Track] {
        (1...count).map { makeTrack("sc:" + String($0), "А", title: String($0)) }
    }

    func testMenuAndSelectionResolveBeforeOfflineAfterPlanOrRankChanges() throws {
        let folder = tempDirectory()
        defer { try? FileManager.default.removeItem(at: folder) }
        let store = PlaylistStore(file: folder.appendingPathComponent("lists"), playlistLimit: { nil })
        let list = tracks(900)
        let id = try XCTUnwrap(store.create(name: "A", tracks: list))
        let saved = try XCTUnwrap(store.playlist(id))
        var draft = PlaylistDraft(saved)
        draft.toggle(499)
        draft.toggle(500)
        let old = try XCTUnwrap(PlaylistOccurrence(saved, draft.rows[499], session: .current))
        let tail = try XCTUnwrap(PlaylistOccurrence(saved, draft.rows[500], session: .current))
        XCTAssertNil(tail.resolve(in: store, limit: 500, available: { _ in true }))
        XCTAssertEqual(tail.resolve(in: store, limit: nil, available: { _ in true })?.index, 500)
        XCTAssertEqual(draft.selection(in: saved, limit: 500, available: { _ in true }).queue.map(\.index), [499])
        XCTAssertTrue(draft.selection(in: saved, limit: 500, available: { $0 == list[500].ref }).queue.isEmpty)
        XCTAssertNil(old.resolve(in: store, limit: nil, available: { _ in false }))
        XCTAssertEqual(store.add([makeTrack("sc:0", "B")], to: id, atStart: true), 1)
        let live = try XCTUnwrap(store.playlist(id))
        XCTAssertNil(old.resolve(in: store, limit: 500, available: { _ in true }))
        XCTAssertEqual(old.resolve(in: store, limit: 2000, available: { _ in true })?.index, 500)
        let selected = draft.selection(in: live, limit: 500, available: { _ in true })
        XCTAssertTrue(selected.queue.isEmpty)
        XCTAssertTrue(selected.locked.contains(499))
        XCTAssertEqual(draft.selection(in: live, limit: nil, available: { _ in true }).queue.map(\.index), [500, 501])
        draft.removeSelection()
        XCTAssertEqual(draft.merge(current: live)?.removedIndices, [500, 501])
    }

    func testCopiesIndependentOfListAndFilterBeforeShuffle() throws {
        let folder = tempDirectory()
        defer { try? FileManager.default.removeItem(at: folder) }
        let store = PlaylistStore(file: folder.appendingPathComponent("lists"), playlistLimit: { nil })
        var list = tracks(900)
        list[500] = list[49]
        let id = try XCTUnwrap(store.create(name: "A", tracks: list, preserveOccurrences: true))
        let second = try XCTUnwrap(store.create(name: "A", tracks: Array(list[43...49])))
        let saved = try XCTUnwrap(store.playlist(id))
        let other = try XCTUnwrap(store.playlist(second))
        let same = PlaylistRows(list, allowed: saved.allowedIndices(limit: 500), playlist: saved) { $0.ref == list[49].ref }
        XCTAssertEqual(same.visible.map(\.index), [49, 500])
        XCTAssertNotNil(same.position(of: same.visible[0]))
        XCTAssertNil(same.position(of: same.visible[1]))
        let otherSpot = PlaylistDraft(other).rows[6]
        let independent = try XCTUnwrap(PlaylistOccurrence(other, otherSpot, session: .current))
        XCTAssertEqual(independent.resolve(in: store, limit: 500, available: { _ in true })?.track, list[500])
        let undo = try XCTUnwrap(same.remove(same.visible[1], from: id, in: store, stillCurrent: { true }))
        XCTAssertEqual(store.playlist(id)?.tracks[49], list[49])
        XCTAssertEqual(store.playlist(second), other)
        XCTAssertEqual(undo(), 1)
        XCTAssertEqual(PlaylistItemIDs.keys(try XCTUnwrap(store.playlist(id))), PlaylistItemIDs.keys(saved))

        let plain = tracks(900)
        var separate = saved
        separate.tracks = plain
        let allowed = separate.allowedIndices(limit: 500)
        let onlyClosed = PlaylistRows(plain, allowed: allowed, playlist: separate) { $0.ref == "sc:501" || $0.ref == "sc:900" }
        XCTAssertEqual(onlyClosed.visible.map(\.index), [500, 899])
        XCTAssertTrue(onlyClosed.playable.isEmpty)
        let downloaded = Set((plain.prefix(30) + plain.suffix(12)).map(\.ref))
        let offline = PlaylistRows(plain, allowed: allowed, playlist: separate) { downloaded.contains($0.ref) }
        XCTAssertEqual(offline.visible.count, 42)
        XCTAssertEqual(offline.playable, Array(plain.prefix(30)))
        struct Seed: RandomNumberGenerator {
            var state: UInt64
            mutating func next() -> UInt64 { state = state &* 6364136223846793005 &+ 1; return state }
        }
        for seed: UInt64 in [1, 42, 73] {
            var rng = Seed(state: seed)
            XCTAssertEqual(Set(offline.playable.shuffled(using: &rng)), Set(plain.prefix(30)))
        }
        separate.owner = "friend"
        XCTAssertNil(separate.allowedIndices(limit: 500))
    }

    func testSparseIdenticalCopiesUndoExactKeysAndRefuseOldMenu() throws {
        let folder = tempDirectory()
        defer { try? FileManager.default.removeItem(at: folder) }
        let store = PlaylistStore(file: folder.appendingPathComponent("lists"), playlistLimit: { nil })
        let copies = Array(repeating: makeTrack("sc:1", "A"), count: 3)
        let id = try XCTUnwrap(store.create(name: "A", tracks: copies, preserveOccurrences: true))
        let before = try XCTUnwrap(store.playlist(id))
        let menu = PlaylistRows(copies, playlist: before) { _ in true }
        var edit = PlaylistDraft(before)
        _ = edit.move(2, by: -2)
        store.applyEditedTracks(try XCTUnwrap(edit.merge(current: before)), in: id)
        let changed = try XCTUnwrap(store.playlist(id))
        let keys = PlaylistItemIDs.keys(before)
        XCTAssertEqual(PlaylistItemIDs.keys(changed), [keys[2], keys[0], keys[1]])
        XCTAssertNil(menu.remove(menu.visible[0], from: id, in: store, stillCurrent: { true }))
        XCTAssertEqual(PlaylistRows(copies, playlist: changed) { _ in true }.position(of: menu.visible[0]), 1)
        var old = PlaylistDraft(before)
        old.toggle(0)
        old.removeSelection()
        XCTAssertEqual(old.merge(current: changed)?.removedIndices, [1])
        let removed = store.removeAt(Array(PlaylistDraft(changed).rows.prefix(2)), from: id)
        XCTAssertEqual(removed.map(\.itemID), [keys[2], keys[0]])
        XCTAssertEqual(store.restore(removed, to: id), 2)
        XCTAssertEqual(store.restore(removed, to: id), 0)
        XCTAssertEqual(PlaylistItemIDs.keys(try XCTUnwrap(store.playlist(id))), PlaylistItemIDs.keys(changed))
    }

    func testUndoEditorBatchRestoresOrderUnlessAnotherEditArrives() throws {
        let folder = tempDirectory()
        defer { try? FileManager.default.removeItem(at: folder) }
        let store = PlaylistStore(file: folder.appendingPathComponent("lists"), playlistLimit: { nil })
        let list = tracks(900)
        let id = try XCTUnwrap(store.create(name: "A", tracks: list))
        let saved = try XCTUnwrap(store.playlist(id))
        var draft = PlaylistDraft(saved)
        draft.toggle(0)
        draft.toggle(499)
        draft.toggle(777)
        draft.removeSelection()
        _ = draft.move(500, by: -500)
        let plan = try XCTUnwrap(draft.merge(current: saved))
        let undo = try XCTUnwrap(store.applyEditedTracks(plan, in: id))
        XCTAssertEqual(store.playlist(id)?.tracks.first, list[500])
        XCTAssertEqual(undo(), 3)
        XCTAssertEqual(undo(), 0)
        let restored = try XCTUnwrap(store.playlist(id))
        XCTAssertEqual(restored.tracks, saved.tracks)
        XCTAssertEqual(PlaylistItemIDs.keys(restored), PlaylistItemIDs.keys(saved))
        let late = try XCTUnwrap(store.applyEditedTracks(plan, in: id))
        XCTAssertEqual(store.add([makeTrack("sc:0", "B")], to: id, atStart: true), 1)
        XCTAssertEqual(late(), 0)
        XCTAssertEqual(store.playlist(id)?.tracks.first?.ref, "sc:0")
    }

    func testFreeDeepAndDisabledCapacityIsAtomicAfterDedupAndAcrossUndo() throws {
        let folder = tempDirectory()
        defer { try? FileManager.default.removeItem(at: folder) }
        final class Policy { var limit: Int? }
        let policy = Policy()
        let file = folder.appendingPathComponent("lists")
        let store = PlaylistStore(file: file, playlistLimit: { policy.limit })
        let list = tracks(2_001)
        let id = try XCTUnwrap(store.create(name: "A", tracks: Array(list.prefix(2_000))))
        policy.limit = 500
        let before = try XCTUnwrap(store.playlist(id))
        let keys = PlaylistItemIDs.keys(before)
        let data = try Data(contentsOf: file)
        XCTAssertNil(store.create(name: "B", tracks: Array(list.prefix(501))))
        XCTAssertEqual(store.add([list.last!], to: id, atStart: true), 0)
        XCTAssertEqual(try Data(contentsOf: file), data)
        for offsets in [[0], [499], [500], [14, 498, 779]] {
            let rows = PlaylistDraft(before).rows
            let removed = store.removeAt(offsets.map { rows[$0] }, from: id)
            let live = try XCTUnwrap(store.playlist(id))
            let allowed = try XCTUnwrap(live.allowedIndices(limit: policy.limit))
            let ids = PlaylistItemIDs.keys(live)
            XCTAssertEqual(allowed.sorted().map { ids[$0] }, Array(keys.indices.filter { !offsets.contains($0) }.prefix(500).map { keys[$0] }))
            XCTAssertEqual(store.restore(removed, to: id), offsets.count)
            XCTAssertEqual(PlaylistItemIDs.keys(try XCTUnwrap(store.playlist(id))), keys)
        }
        let small = try XCTUnwrap(store.create(name: "B", tracks: Array(list.prefix(499))))
        XCTAssertEqual(store.add([list[499], list[500]], to: small, atStart: false), 0)
        XCTAssertEqual(store.add([list[0], list[499], list[499]], to: small, atStart: false), 1)
        XCTAssertEqual(store.add([list[500]], to: small, atStart: true), 0)
        policy.limit = 2_000
        XCTAssertEqual(store.add([list.last!], to: id, atStart: false), 0)
        policy.limit = nil
        XCTAssertEqual(store.add([list.last!], to: id, atStart: false), 1)
    }
}
