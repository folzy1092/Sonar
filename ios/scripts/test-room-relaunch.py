#!/usr/bin/env python3
"""Q07. Реальные методы входа и возврата, файл очереди между двумя процессами Swift. Без сети и звука."""
from pathlib import Path
import runpy
import subprocess
import tempfile

h = runpy.run_path(str(Path(__file__).with_name("test-import-versions.py")))
engine = (h["ios"] / "Sonar/Playback/PlaybackEngine.swift").read_text()
room = (h["core"] / "Rooms/RoomPlayback.swift").read_text()
section = h["section"]
with tempfile.TemporaryDirectory(prefix="sonar-room-resume-") as tmp:
    root = Path(tmp)
    h["build"](root)
    tests = root / "Tests/SonarTests"
    (tests / "RoomRelaunchTests.swift").write_text(r'''
import Foundation
import XCTest
@testable import Sonar
struct BlendFixedTempoTarget {}
typealias FixedTempoSelection = BlendFixedTempoTarget
extension RestoreMode {
    @MainActor static func current(_ settings: SettingsStore) -> Self { .queue }
}
''' + section(room, "enum RoomContext {", "/// Решения плеера") + r'''
@MainActor final class RoomDeck {
    enum BlendPartyStore {
        @MainActor static let shared = Party()
        final class Party {
            func enteringRoom() {}
            func returnedFromRoom() {}
        }
    }
    var playbackBlocked = false, isRecapQueue = false, hasTrackSound = false
    var recapBefore: PlaybackSnapshot?, scopedTempoTarget: BlendFixedTempoTarget?, rate: Float = 1
    var provisionalItem: Int?
    var roomReturn: RoomQueueReturn?
    var snapAccount = "me"
    var contextTitle: String { data?.context ?? emptyContext }
    var emptyContext = ""
    var current: Track? { data?.current }
    var inRoom: Bool { RoomContext.isRoom(contextTitle) }
    var privacy: PlaybackPrivacy { data?.privacy ?? PlaybackPrivacy(PrivateSession.shared.mark) }
    var data: PlaybackSnapshot?, pending: PlaybackSnapshot?
    var installs = 0, opens = 0
    var nowPlaying: RoomDeck { self }
    var snapshotWriter: RoomDeck { self }
    func update() {}
    func schedule() { pending = snapshotToPersist() }
    func dropQueueInMemory() { data = nil; roomReturn = nil; emptyContext = "" }
    func pauseForRoom() {}
    static func isLocal(_ ref: String) -> Bool { false }
    func currentSnapshot() -> PlaybackSnapshot? { data }
    func play(_ list: [Track], at index: Int, context: String) {
        opens += 1
        data = PlaybackSnapshot(tracks: list, order: [0], pos: index, position: 0, context: context,
                                shuffle: false, repeatMode: .off, autoRefs: [], privacy: PlaybackPrivacy(PrivateSession.shared.mark))
    }
    func install(_ snapshot: PlaybackSnapshot, moved: Bool, roomTempo: RoomQueueReturn.Tempo?, named: Bool) {
        installs += 1
        data = snapshot
    }
    func resume(_ saved: PlaybackSnapshot) { apply(saved, mode: .queue) }
    func diskSnapshot() -> PlaybackSnapshot? { snapshotToPersist() }
''' + section(engine, "    private var visiblePlayback:", "\n") + "\n"
    + section(engine, "    func open(_ track: Track, inRoom", "    /// Отзываем загрузку")
    + section(engine, "    func endRoom(_ id:", "    private func applyRate(")
    + section(engine, "    private func apply(_ saved:", "    private func install(")
    + section(engine, "    private func snapshotToPersist()", "    /// Пользователь что-то сделал") + r'''
}

@MainActor final class RoomRelaunchTests: XCTestCase {
    let directory = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
    var disk: PlaybackSnapshotStore {
        .init(root: directory.appendingPathComponent("store"), legacyFile: directory.appendingPathComponent("legacy"))
    }
    var pid: URL { directory.appendingPathComponent("pid") }
    func testFirstLaunch() throws {
        let deck = RoomDeck()
        let a = makeTrack("sc:1", "A")
        let saved = PlaybackSnapshot(tracks: [a, makeTrack("sc:2", "B"), a], order: [2,1,0],
            pos: 2, position: 37.5, context: "Личный список", shuffle: true, repeatMode: .off, autoRefs: [],
            privacy: PlaybackPrivacy(PrivateSession.shared.mark), marks: QueueMarks(manual: [1], pinned: [2]))
        deck.data = saved
        XCTAssertTrue(deck.open(makeTrack("sc:3", "R"), inRoom: "r1"))
        let pending = try XCTUnwrap(deck.pending)
        XCTAssertEqual(pending.current?.ref, "sc:1")
        XCTAssertEqual(pending, deck.diskSnapshot())
        let json = try XCTUnwrap(SnapshotCodec.encode(pending, account: "me", seq: 1, savedAt: Date()))
        XCTAssertTrue(try disk.save(account: "me", seq: 1, body: json))
        XCTAssertFalse(json.contains("room:r1"))
        XCTAssertFalse(json.contains("sc:3"))
        PrivateSession.shared.set(true)
        PrivateSession.shared.set(false)
        XCTAssertNil(deck.diskSnapshot())
        deck.endRoom("r2")
        XCTAssertEqual(deck.installs, 0)
        deck.endRoom("r1")
        deck.endRoom("r1")
        XCTAssertEqual(deck.installs, 1)
        XCTAssertEqual(deck.opens, 1)
        XCTAssertEqual(deck.data?.order, saved.order)
        XCTAssertEqual(deck.data?.privacy, saved.privacy)
        XCTAssertNil(deck.diskSnapshot())
        XCTAssertTrue(deck.open(makeTrack("sc:4", "R"), inRoom: "r2"))
        deck.snapAccount = "other"
        deck.endRoom("r2")
        XCTAssertNil(deck.data)
        try String(ProcessInfo.processInfo.processIdentifier).write(to: pid, atomically: true, encoding: .utf8)
    }

    func testRelaunch() throws {
        XCTAssertNotEqual(try String(contentsOf: pid, encoding: .utf8), String(ProcessInfo.processInfo.processIdentifier))
        XCTAssertNil(disk.startup(account: "other", mode: .queue).snapshot)
        let snapshot = try XCTUnwrap(disk.startup(account: "me", mode: .queue).snapshot)
        let deck = RoomDeck()
        deck.resume(snapshot)
        deck.endRoom("r1")
        XCTAssertEqual(deck.opens, 0)
        XCTAssertEqual(deck.installs, 1)
        XCTAssertEqual(deck.data?.order, [2,1,0])
        XCTAssertEqual(deck.data?.pos, 2)
        XCTAssertEqual(deck.data?.position, 37.5)
        XCTAssertEqual(deck.data?.context, "Личный список")
        XCTAssertEqual(deck.data?.marks, QueueMarks(manual: [1], pinned: [2]))
        let restored = try XCTUnwrap(deck.data)
        XCTAssertTrue(deck.open(makeTrack("sc:7", "R"), inRoom: "r2"))
        deck.endRoom("r1")
        XCTAssertEqual(deck.data?.context, "room:r2")
        XCTAssertEqual(deck.installs, 1)
        deck.endRoom("r2")
        deck.endRoom("r2")
        XCTAssertEqual(deck.installs, 2)
        XCTAssertEqual(deck.opens, 1)
        XCTAssertEqual(deck.data, restored)
    }
}
''')
    for flags, method in (([], "testFirstLaunch"), (["--skip-build"], "testRelaunch")):
        result = subprocess.run(["swift", "test", "--package-path", tmp, "--jobs", "1", *flags,
                                 "--filter", "RoomRelaunchTests/" + method], timeout=600,
                                stdout=subprocess.PIPE, text=True)
        print(result.stdout)
        result.check_returncode()
        assert method in result.stdout and (tests / "pid").is_file()
