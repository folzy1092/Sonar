import XCTest
@testable import Sonar

/// Транспорт не нужен: проверяем настоящий порядок, модель снимка и связи с сохранёнными местами.
@MainActor
final class PlaylistQueueTests: XCTestCase {
    private func makeList(_ count: Int = 900) -> SonarPlaylist {
        var tracks = (1...count).map { makeTrack("sc:\($0)", "A") }
        tracks[500] = tracks[49]
        return SonarPlaylist(id: "pl_test", name: "Одинаковое имя", tracks: tracks, hidden: false, createdAt: 1, updatedAt: 2)
    }

    private func start(_ list: SonarPlaylist, free: Bool = false,
                       visible: (Track) -> Bool = { _ in true }) throws -> PlaylistQueue {
        let rows = PlaylistRows(list.tracks, allowed: list.allowedIndices(limit: free ? 500 : nil), playlist: list, where: visible)
        return try XCTUnwrap(rows.provenance(limited: free))
    }

    func testT04NextRepeatAndDistinctManualCopySurviveExpiration() throws {
        let list = makeList(2000)
        var binding = try start(list)
        var tracks = list.tracks
        let limited = binding.refresh(tracks: &tracks, order: Array(list.tracks.indices), pos: 498, limit: 500,
                                      continuous: true, shuffle: false, ownerChanged: false, playlist: { _ in list }, local: { _ in true })
        XCTAssertEqual(limited.order, Array(0..<500))
        XCTAssertEqual(limited.pos, 498)
        XCTAssertFalse(limited.moved)
        XCTAssertTrue(limited.invalidated)
        let last = try XCTUnwrap(QueueMath.nextPos(limited.pos, length: limited.order.count, repeat: .off, manual: false))
        XCTAssertEqual(limited.order[last], 499)
        XCTAssertNil(QueueMath.nextPos(last, length: limited.order.count, repeat: .off, manual: false))
        XCTAssertEqual(QueueMath.nextPos(last, length: limited.order.count, repeat: .all, manual: false), 0)
        XCTAssertEqual(QueueMath.nextPos(last, length: limited.order.count, repeat: .one, manual: false), last)
        tracks.append(list.tracks[500])
        let manual = tracks.count - 1
        let mixed = binding.refresh(tracks: &tracks, order: [49, 499, 500, manual], pos: 1, limit: 500,
                                    continuous: true, shuffle: false, ownerChanged: false, playlist: { _ in list }, local: { _ in true })
        XCTAssertEqual(mixed.order, [49, 499, manual])
        XCTAssertEqual(mixed.pos, 1)
        XCTAssertEqual(tracks.count, 2001)
    }

    func testT10SnapshotTrimOfflineAndTrackOnlyRetainExactOccurrence() throws {
        let list = makeList()
        var binding = try start(list)
        var tracks = list.tracks
        tracks.append(list.tracks[500])
        let keys = PlaylistVersion.keys(list)
        binding.links[600] = PlaylistQueue.Link(list, itemID: keys[600], primary: false)
        let saved = PlaybackSnapshot(tracks: tracks, order: [49, 499, 500, 900, 600], pos: 2, position: 12.5,
                                     context: list.name, shuffle: false, repeatMode: .one, autoRefs: [], playlistQueue: binding)
        let encoded = try XCTUnwrap(SnapshotCodec.encode(saved, account: "A", seq: 1, savedAt: Date()))
        XCTAssertNil(SnapshotCodec.parse(encoded, account: "B"))
        let restored = try XCTUnwrap(SnapshotCodec.parse(encoded, account: "A"))
        let currentSlot = restored.order[restored.pos]
        XCTAssertEqual(restored.playlistQueue?.links[currentSlot]?.queueID, binding.links[500]?.queueID)
        XCTAssertEqual(restored.playlistQueue?.links[currentSlot]?.itemID, keys[500])
        XCTAssertNil(restored.playlistQueue?.links[restored.order[3]])
        let single = try XCTUnwrap(restored.restored(.track))
        XCTAssertEqual(single.playlistQueue?.links[0]?.itemID, keys[500])
        XCTAssertEqual(single.playlistQueue?.source?.visible, [keys[500]])
        var offline = try XCTUnwrap(SnapshotRestore.queue(tracks: restored.tracks, order: restored.order,
            pos: restored.pos, offline: true, playlistQueue: restored.playlistQueue, isAvailable: { $0.ref == list.tracks[49].ref }))
        var state = try XCTUnwrap(offline.playlistQueue)
        let next = state.refresh(tracks: &offline.tracks, order: offline.order, pos: offline.pos, limit: 500,
                                 continuous: false, shuffle: false, ownerChanged: false, playlist: { _ in list }, local: { _ in true })
        XCTAssertTrue(next.moved)
        XCTAssertEqual(next.order.count, 2)
        XCTAssertNil(state.links[next.order[next.pos]])
        let trimmed = saved.trimmed(limit: 2)
        XCTAssertEqual(trimmed.playlistQueue?.links[trimmed.order[trimmed.pos]]?.itemID, keys[500])
        var bad = restored
        bad.playlistQueue?.links[-1] = binding.links[500]
        XCTAssertNil(SnapshotCodec.validated(bad))
        var legacy = saved
        legacy.playlistQueue = nil
        XCTAssertNil(SnapshotCodec.parse(SnapshotCodec.encode(legacy, account: "A", seq: 1, savedAt: Date()), account: "A")?.playlistQueue)
    }

    func testT12SoftFinishOnlyForAudiblePassNoPauseResumeOrOwnerCarry() throws {
        let list = makeList()
        var binding = try start(list)
        var tracks = list.tracks + [list.tracks[500]]
        let playing = binding.refresh(tracks: &tracks, order: [499, 500, 501, 900], pos: 1, limit: 500,
                                      continuous: true, shuffle: false, ownerChanged: false, playlist: { _ in list }, local: { _ in true })
        XCTAssertEqual(playing.order, [499, 500, 900])
        XCTAssertEqual(playing.finishing, 500)
        XCTAssertFalse(playing.moved)
        let paused = binding.refresh(tracks: &tracks, order: playing.order, pos: playing.pos, limit: 500,
                                     continuous: false, shuffle: false, ownerChanged: false, playlist: { _ in list }, local: { _ in true })
        XCTAssertNil(paused.finishing)
        XCTAssertTrue(paused.moved)
        XCTAssertEqual(paused.order, [499, 900])
        XCTAssertEqual(paused.pos, 1)
        let other = binding.refresh(tracks: &tracks, order: paused.order, pos: 0, limit: nil,
                                    continuous: true, shuffle: false, ownerChanged: true, playlist: { _ in list }, local: { _ in true })
        XCTAssertEqual(other.order, [900])
        XCTAssertTrue(other.moved)
        XCTAssertNil(other.finishing)
    }

    func testRepeatedLimitChangesReuseStableSlotsAndRespectUserDeletion() throws {
        let list = makeList()
        var state = try start(list)
        let seed = state.links[700]?.queueID
        var tracks = list.tracks
        var order = Array(tracks.indices)
        order.removeAll { $0 == 600 }
        state.edited([600], removed: true)
        for _ in 0..<4 {
            let free = state.refresh(tracks: &tracks, order: order, pos: 200, limit: 500,
                                     continuous: true, shuffle: false, ownerChanged: false,
                                     playlist: { _ in list }, local: { _ in true })
            XCTAssertEqual(free.order, Array(0..<500))
            let deep = state.refresh(tracks: &tracks, order: free.order, pos: free.pos, limit: nil,
                                     continuous: false, shuffle: false, ownerChanged: false,
                                     playlist: { _ in list }, local: { _ in true })
            XCTAssertEqual(deep.order, order)
            XCTAssertEqual(tracks.count, list.tracks.count)
            XCTAssertEqual(state.links[700]?.queueID, seed)
            XCTAssertEqual(deep.pos, 200)
            order = deep.order
        }
    }

    func testRevisionPromotes501AndRestoresVisibleTailOnly() throws {
        var list = makeList()
        let keys = PlaylistVersion.keys(list)
        var state = try start(list, free: true)
        var tracks = Array(list.tracks.prefix(500))
        let origin = state.links[498]?.queueID
        list.tracks.removeFirst()
        list.versionKeys = Array(keys.dropFirst())
        list.updatedAt += 1
        let revisited = state.refresh(tracks: &tracks, order: Array(0..<500), pos: 498, limit: 500, continuous: true,
                                      shuffle: false, ownerChanged: false, playlist: { _ in list }, local: { _ in true })
        XCTAssertEqual(revisited.order.count, 500)
        XCTAssertEqual(state.links[revisited.order[revisited.pos]]?.queueID, origin)
        XCTAssertEqual(state.links[revisited.order[499]]?.itemID, keys[500])
        XCTAssertEqual(state.links[revisited.order[499]]?.revision, 3)
        let deep = state.refresh(tracks: &tracks, order: revisited.order, pos: revisited.pos, limit: nil, continuous: false,
                                 shuffle: true, ownerChanged: false, playlist: { _ in list }, local: { _ in true })
        XCTAssertEqual(deep.order.count, 899)
        XCTAssertEqual(Set(deep.order.compactMap { state.links[$0]?.itemID }), Set(keys.dropFirst()))
        XCTAssertFalse(deep.moved)
        XCTAssertEqual(deep.order.prefix(500), revisited.order[...])
        var selected = try start(list, free: true) { $0.ref == "sc:2" || $0.ref == "sc:899" }
        var small = [list.tracks[0]]
        let filtered = selected.refresh(tracks: &small, order: [0], pos: 0, limit: nil, continuous: false, shuffle: false,
                                        ownerChanged: false, playlist: { _ in list }, local: { _ in true })
        XCTAssertEqual(filtered.order.map { small[$0].ref }, ["sc:2", "sc:899"])
    }
}
