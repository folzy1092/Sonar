import Foundation
import XCTest
@testable import Sonar

@MainActor
final class LibraryBatchTests: XCTestCase {
    private let a = makeTrack("sc:1000101010101", "A")
    private let b = makeTrack("yt:1000101010102", "B")
    private let local = makeTrack("local:1000101010103", "C")

    func testFreeLikesBoundaryPreservesCopiesAndOrder() async throws {
        let root = tempDirectory()
        defer { try? FileManager.default.removeItem(at: root) }
        let store = LibraryStore(file: root.appendingPathComponent("library.json"))
        let seed = (1...499).map { makeTrack("sc:"+String($0), "T") }
        XCTAssertEqual(store.addLikes(seed + seed), 499)
        var failures = 0
        store.testingFree = { true }
        store.likesFull = { failures += 1 }
        XCTAssertNil(store.addLikes([a,b]))
        XCTAssertEqual(store.addLikes([a,a]), 1)
        store.toggleLike(b)
        XCTAssertEqual(failures, 2)
        XCTAssertFalse(store.isLiked(b))
        store.testingFree = { false }
        store.toggleLike(b)
        store.testingFree = { true }
        store.toggleLike(local)
        XCTAssertFalse(store.isLiked(local))
        store.toggleLike(a)
        XCTAssertTrue(store.isLiked(b))
        XCTAssertEqual(store.liked.map(\.ref), ([b]+seed).map(\.ref))
    }

    func testEditsPersistOnceAcrossCopiesAndRespectNewerChanges() async throws {
        let root = tempDirectory()
        defer { try? FileManager.default.removeItem(at: root) }
        let url = root.appendingPathComponent("library.json")
        let store = LibraryStore(file: url)
        XCTAssertFalse(store.degraded)
        store.toggleLike(a)
        store.rememberMoods(["work"], for: a.ref)
        let action = LibraryBatch.Action.tag("night", add: true)
        let chosen = LibraryBatch([a,a,b,local])
        let facts = { (track: Track) in LibraryBatch.Facts(moods: store.moods(for: track.ref)) }
        let first = await chosen.checked(action, applying: false, retry: false, current: { true },
                                         facts: facts, lookup: { _ in XCTFail(); return [] }, progress: { _ in })
        let preview = try XCTUnwrap(first)
        XCTAssertEqual(preview.rows.map(\.count), [2,1,1])
        store.rememberMoods(["run"], for: b.ref)
        let second = await preview.checked(action, applying: true, retry: false, current: { true },
                                           facts: facts, lookup: { _ in XCTFail(); return [] }, progress: { _ in })
        var ready = try XCTUnwrap(second)
        var calls = 0
        store.onChange = { calls += 1 }
        ready.commit(current: { true }, preferences: store.applyBatch, downloads: { _,_ in XCTFail(); return .failed })
        XCTAssertEqual(ready.rows.map(\.state), [.done,.changed,.done])
        XCTAssertEqual(calls, 1)
        let other = LibraryStore(file: url)
        XCTAssertEqual(other.liked, [a])
        XCTAssertEqual(other.likedAt, store.likedAt)
        XCTAssertEqual(other.moods(for: a.ref), ["work","night"])
        XCTAssertEqual(other.moods(for: b.ref), ["run"])
        XCTAssertEqual(other.moods(for: local.ref), ["night"])
        XCTAssertFalse(store.applyBatch(preview.rows))
        let retry = await ready.checked(action, applying: false, retry: true, current: { true },
                                        facts: facts, lookup: { _ in [] }, progress: { _ in })
        XCTAssertEqual(retry?.rows.map(\.state), [.done,.ready,.done])
        XCTAssertEqual(retry?.rows[1].after, .moods(["run","night"]))
    }

    func testSourcePreviewIsNotPermissionToWriteAfterAccountSwitch() async throws {
        let chosen = LibraryBatch([a,b,local])
        let action = LibraryBatch.Action.source(.ym)
        var live = true
        let first = await chosen.checked(action, applying: false, retry: false, current: { live },
                                         facts: { _ in .init() }, lookup: { $0 == self.a ? [.sc, .ym] : [.yt] }, progress: { _ in })
        let preview = try XCTUnwrap(first)
        XCTAssertEqual(preview.rows.map(\.state), [.ready,.missing,.missing])
        let late = await preview.checked(action, applying: true, retry: false, current: { live }, facts: { _ in .init() },
                                         lookup: { _ in live = false; return [.sc,.ym] }, progress: { _ in })
        XCTAssertNil(late)
        var fresh = preview
        fresh.commit(current: { false }, preferences: { _ in XCTFail(); return true }, downloads: { _,_ in XCTFail(); return .done })
        XCTAssertEqual(fresh.rows, preview.rows)
        fresh.commit(current: { true }, preferences: { _ in false }, downloads: { _,_ in XCTFail(); return .done })
        XCTAssertEqual(fresh.rows.map(\.state), [.failed,.missing,.missing])
    }

    func testDownloadFailureQueuedAndRetryOnlyErrors() async throws {
        let selected = LibraryBatch([a,b,b,local])
        let first = await selected.checked(.save, applying: false, retry: false, current: { true }, facts: { _ in .init() },
                                           lookup: { _ in XCTFail(); return [] }, progress: { _ in })
        var plan = try XCTUnwrap(first)
        plan.commit(current: { true }, preferences: { _ in XCTFail(); return false }, downloads: { _,save in
            XCTAssertTrue(save)
            return .queued
        })
        XCTAssertEqual(plan.rows.map(\.state), [.queued,.queued,.missing])
        plan.refreshQueued { $0 == self.a.ref ? .done : .failed }
        let retry = await plan.checked(.save, applying: false, retry: true, current: { true },
                                       facts: { track in XCTAssertNotEqual(track, self.a); return .init() },
                                       lookup: { _ in XCTFail(); return [] }, progress: { _ in })
        XCTAssertEqual(retry?.rows.map(\.state), [.done,.ready,.missing])
        XCTAssertEqual(plan.rows[1].preview(.drop, facts: .init(downloaded: true), services: []).state, .ready)
        XCTAssertEqual(plan.rows[1].preview(.save, facts: .init(online: false), services: []).state, .failed)
        XCTAssertEqual(plan.rows[1].preview(.save, facts: .init(downloaded: true), services: []).state, .same)
    }

    func testReplacementAfterPreviewIsNotDeleted() async throws {
        let root = tempDirectory()
        defer { try? FileManager.default.removeItem(at: root) }
        let file = root.appendingPathComponent("copy")
        try Data([1]).write(to: file)
        let facts = { (_: Track) in LibraryBatch.Facts(downloaded: true, stamp: AudioFileStamp(path: file.path)) }
        let preview = await LibraryBatch([a]).checked(.drop, applying: false, retry: false, current: { true },
                                                     facts: facts, lookup: { _ in [] }, progress: { _ in })
        try Data([2,3]).write(to: file)
        let checked = await preview?.checked(.drop, applying: true, retry: false, current: { true },
                                             facts: facts, lookup: { _ in [] }, progress: { _ in })
        XCTAssertEqual(checked?.rows.first?.state, .changed)
    }

    func testRepairChoosesAnotherPlayableSourceAndKeepsOriginalLike() async throws {
        let root = tempDirectory()
        defer { try? FileManager.default.removeItem(at: root) }
        let file = root.appendingPathComponent("library.json")
        let store = LibraryStore(file: file)
        store.toggleLike(a)
        store.rememberSource(.ym, for: a.ref)
        let batch = LibraryBatch([a,a])
        let facts = { (track: Track) in LibraryBatch.Facts(pinned: store.source(for: track.ref)) }
        let first = await batch.checked(.repair, applying: false, retry: false, current: { true }, facts: facts,
                                        lookup: { _ in [.sc,.ym,.sp,.local,.yt] }, progress: { _ in })
        let preview = try XCTUnwrap(first)
        XCTAssertEqual(preview.rows.first?.before, .pin(.ym))
        XCTAssertEqual(preview.rows.first?.after, .pin(.yt))
        XCTAssertEqual(store.source(for: a.ref), .ym)
        let invalid = await preview.checked(.repair, applying: true, retry: false, current: { true },
                                            facts: facts, lookup: { _ in [.sc,.ym,.sp] }, progress: { _ in })
        XCTAssertEqual(invalid?.rows.first?.state, .changed)
        let second = await preview.checked(.repair, applying: true, retry: false, current: { true }, facts: facts,
                                           lookup: { _ in [.sc,.ym,.sp,.local,.yt] }, progress: { _ in })
        var ready = try XCTUnwrap(second)
        ready.commit(current: { true }, preferences: store.applyBatch, downloads: { _,_ in XCTFail(); return .failed })
        XCTAssertEqual(ready.rows.map(\.state), [.done])
        let reopened = LibraryStore(file: file)
        XCTAssertEqual(reopened.source(for: a.ref), .yt)
        XCTAssertEqual(reopened.liked, [a])
        XCTAssertEqual(reopened.likedAt, store.likedAt)
    }

    func testRepairNeverWritesAnUnconfirmedAlternative() async {
        let checked = await LibraryBatch([a]).checked(.repair, applying: false, retry: false, current: { true },
                                                     facts: { _ in .init(pinned: .ym) },
                                                     lookup: { _ in [.sc,.ym,.sp,.local] }, progress: { _ in })
        XCTAssertEqual(checked?.rows.first?.state, .missing)
        let offline = await LibraryBatch([a]).checked(.repair, applying: false, retry: false, current: { true },
                                                     facts: { _ in .init(online: false) },
                                                     lookup: { _ in XCTFail(); return [] }, progress: { _ in })
        XCTAssertEqual(offline?.rows.first?.state, .failed)
    }

    func testLongListDoesNotRepeatWork() async {
        let tracks = (0..<2000).map { makeTrack("sc:\($0 % 500)", "Artist") }
        let selected = LibraryBatch(tracks)
        let ready = await selected.checked(.tag("party", add: false), applying: false, retry: false,
                                           current: { true }, facts: { _ in .init(moods: ["party", "run"]) },
                                           lookup: { _ in XCTFail(); return [] }, progress: { _ in })
        XCTAssertEqual(ready?.rows.count, 500)
        XCTAssertTrue(ready?.rows.allSatisfy { $0.count == 4 && $0.after == .moods(["run"]) } == true)
    }
}
