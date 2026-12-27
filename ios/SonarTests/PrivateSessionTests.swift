import XCTest
@testable import Sonar

@MainActor
final class PrivateSessionTests: XCTestCase {
    func testSessionIsLocalAndBothEdgesInvalidateCallbacks() throws {
        let session = PrivateSession()
        let start = try XCTUnwrap(session.mark)
        XCTAssertFalse(session.set(false))
        XCTAssertTrue(session.publicSince(start))
        XCTAssertTrue(session.set(true))
        XCTAssertFalse(session.publicSince(start))
        XCTAssertNil(session.mark)
        XCTAssertFalse(session.publicSince(nil))
        XCTAssertFalse(PrivateSession().active)
        XCTAssertTrue(session.set(false))
        XCTAssertFalse(session.publicSince(start))
        let publicAgain = session.mark
        session.reset()
        XCTAssertFalse(session.publicSince(publicAgain))
        session.set(true)
        session.reset()
        XCTAssertFalse(session.active)
    }

    func testHistoryDoesNotCountPrivateAndOverlappingPlaysEvenWhenFinishedLate() {
        let directory = tempDirectory()
        defer { try? FileManager.default.removeItem(at: directory) }
        let file = directory.appendingPathComponent("history.json")
        let session = PrivateSession()
        let history = PlayHistory(file: file, session: session)
        let first = makeTrack("sc:1", "a"), hidden = makeTrack("sc:2", "b"), last = makeTrack("sc:3", "c")
        let old = PlaybackPrivacy(session.mark)
        history.record(first, privacy: old)
        session.set(true)
        let privatePlay = PlaybackPrivacy(session.mark)
        history.record(hidden, privacy: privatePlay)
        history.finished(hidden)
        history.skipped(hidden)
        session.set(false)
        history.ended(first, listenedMs: 198_000, manualSkip: false, privacy: old)
        history.record(hidden, privacy: privatePlay)
        history.ended(hidden, listenedMs: 198_000, manualSkip: false, privacy: privatePlay)
        let current = PlaybackPrivacy(session.mark)
        history.record(last, privacy: current)
        history.ended(last, listenedMs: 198_000, manualSkip: false, privacy: current)
        let disk = PlayHistory(file: file)
        XCTAssertEqual(disk.recent.map(\.ref), [last.ref, first.ref])
        XCTAssertEqual(disk.signals.filter { $0.ref == first.ref }.count, 1)
        XCTAssertEqual(disk.signals.filter { $0.ref == last.ref }.count, 2)
        XCTAssertFalse(disk.signals.contains { $0.ref == hidden.ref })
    }

    func testSnapshotAndPresenceDropPrivateQueueOnNextPublicOccurrence() throws {
        let session = PrivateSession()
        let tracks = [makeTrack("sc:1", "a"), makeTrack("sc:2", "b"), makeTrack("sc:3", "c")]
        var snapshot = PlaybackSnapshot(tracks: tracks, order: [1, 0, 2], pos: 1, position: 32,
                                        context: "Личный список", shuffle: true, repeatMode: .off,
                                        autoRefs: [], privacy: PlaybackPrivacy(session.mark))
        XCTAssertEqual(snapshot.publicSnapshot(at: session.mark)?.tracks, tracks)
        session.set(true)
        XCTAssertNil(snapshot.publicSnapshot(at: session.mark))
        let fromRoom = try XCTUnwrap(snapshot.restored(.track))
        session.set(false)
        XCTAssertNil(snapshot.publicSnapshot(at: session.mark))
        XCTAssertNil(fromRoom.publicSnapshot(at: session.mark))
        snapshot.pos = 2
        snapshot.privacy?.selection = session.mark
        let safe = try XCTUnwrap(snapshot.publicSnapshot(at: session.mark))
        XCTAssertEqual(safe.tracks, [tracks[2]])
        XCTAssertEqual(safe.context, "")
        let state = NowPush.state(safe, isPlaying: true, deviceId: "phone", now: Date())
        XCTAssertEqual(state.queue, [tracks[2].ref])
        XCTAssertEqual(state.queueIndex, 0)
        XCTAssertNil(state.context)
        session.reset()
        XCTAssertNil(snapshot.publicSnapshot(at: session.mark))
    }
}
