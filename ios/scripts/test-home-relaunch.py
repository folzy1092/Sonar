#!/usr/bin/env python3
"""K02. Два процесса Swift, настоящий диск и методы карточки. Вместо деки — счётчик старта."""
from pathlib import Path
import runpy
import subprocess
import tempfile

harness = runpy.run_path(str(Path(__file__).with_name("test-import-versions.py")))
engine = (harness["ios"] / "Sonar/Playback/PlaybackEngine.swift").read_text()
card = harness["section"](engine, "    struct HomeContinuation:", "    func userResume()")
visible = harness["section"](engine, "    private var visiblePlayback:", "\n")
with tempfile.TemporaryDirectory(prefix="sonar-relaunch-") as tmp:
    root = Path(tmp)
    harness["build"](root)
    suite = root / "Tests/SonarTests"
    (suite / "HomeRelaunchTests.swift").write_text(r'''
import Foundation
import XCTest
@testable import Sonar

@MainActor final class Deck {
    struct PlaylistStamp { let limit: Int? = nil }
    enum HiddenPlaylists { static func isHidden(_ id: String) -> Bool { false } }
    final class RemovedTracks { @MainActor static let shared = RemovedTracks(); var refs: Set<String> = [] }
    final class OfflineMode { @MainActor static let shared = OfflineMode(); var isOn = false }
    enum PlaylistStore { @MainActor static let shared = Sonar.PlaylistStore(file: file("lists.json")) }
    static func isLocal(_ ref: String) -> Bool { false }
    var isPlaying = false, isLoading = false, queueEnded = false, playbackBlocked = false
    var sharedSessionProtected = false, playingPreview = false, holdsOfflineStop = false
    var provisionalItem: Int?, sessionActivation = Interrupt(), lastFailedRef: String?
    struct Interrupt { let interrupted = false }
    var failedListening = false, isInAuto = false, duration = 120.0
    var privacy = PlaybackPrivacy(PrivateSession.shared.mark)
    var starts = 0
    let data: PlaybackSnapshot
    var order: [Int] { data.order }
    var pos: Int
    var contextTitle: String { data.context }
    var current: Track? { data.tracks[order[pos]] }
    var legacySelection: PlaybackLegacyOwnership.Selection? {
        .init(generation: 1, slot: 0, queue: 1, trackIndex: order[pos], ref: current!.ref)
    }
    var playlistQueue: PlaylistQueue? { data.playlistQueue }
    var homeOrigin: PlaybackOrigin? { data.origin }
    var position: Double { data.position }
    init(_ data: PlaybackSnapshot) { self.data = data; self.pos = data.pos }
    func refreshPlaylistQueue(continuous: Bool) -> Bool { !continuous }
    func userResume() { starts += 1 }
''' + visible + "\n" + card + r'''
}

func file(_ name: String) -> URL {
    URL(fileURLWithPath: #filePath).deletingLastPathComponent().appendingPathComponent(name)
}
@MainActor final class HomeRelaunchTests: XCTestCase {
    func store(_ name: String) -> PlaybackSnapshotStore {
        .init(root: file(name), legacyFile: file(name + ".legacy"))
    }
    func testFirstLaunch() throws {
        let twice = makeTrack("sc:1", "A")
        let tracks = [twice, makeTrack("sc:2", "B"), twice, makeTrack("sc:3", "C")]
        let list = SonarPlaylist(id:"pl_1", name:"Сборник", tracks: tracks, hidden:false, createdAt:1, updatedAt:2)
        XCTAssertTrue(Deck.PlaylistStore.shared.applySynced(upsert:[list]))
        let bound = PlaylistRows(tracks, allowed: list.allowedIndices(limit:nil), playlist:list, where:{ _ in true })
        for name in ["playlist", "album"] {
            let snapshot = PlaybackSnapshot(tracks:tracks, order:[1,0,2,3], pos:2, position:42.5,
                context:list.name, shuffle:true, repeatMode:.off, autoRefs:[],
                playlistQueue:name == "playlist" ? bound.provenance(limited:false) : nil,
                origin:name == "playlist" ? .playlist : .album("scalb:1", count:tracks.count))
            let json = try XCTUnwrap(SnapshotCodec.encode(snapshot, account:"A", seq:1, savedAt:Date()))
            XCTAssertTrue(try store(name).save(account:"A", seq:1, body:json))
        }
        try String(ProcessInfo.processInfo.processIdentifier).write(to:file("pid"), atomically:true, encoding:.utf8)
    }

    func testRelaunch() throws {
        XCTAssertNotEqual(try String(contentsOf:file("pid"), encoding:.utf8), String(ProcessInfo.processInfo.processIdentifier))
        for name in ["playlist", "album"] {
            let disk = store(name)
            XCTAssertNil(disk.startup(account:"B", mode:.queue).snapshot)
            let snapshot = try XCTUnwrap(disk.startup(account:"A", mode:.queue).snapshot)
            let deck = Deck(try XCTUnwrap(snapshot.restored(.queue)))
            let card = try XCTUnwrap(deck.homeContinuation)
            XCTAssertEqual([card.row, card.total], [3,4])
            XCTAssertEqual(card.seconds, 42.5)
            XCTAssertEqual(deck.starts, 0)
            deck.pos = 1
            XCTAssertEqual(deck.homeContinuation?.row, 1)
            deck.continueFromHome(card)
            XCTAssertEqual(deck.starts, 0)
            deck.pos = 2
            deck.lastFailedRef = "sc:1"
            XCTAssertNil(deck.homeContinuation)
            deck.lastFailedRef = nil
            Deck.OfflineMode.shared.isOn = true
            XCTAssertNil(deck.homeContinuation)
            Deck.OfflineMode.shared.isOn = false
            deck.continueFromHome(card)
            XCTAssertEqual(deck.starts, 1)
            PrivateSession.shared.set(true)
            XCTAssertNil(deck.homeContinuation)
            PrivateSession.shared.set(false)
            deck.continueFromHome(card)
            XCTAssertEqual(deck.starts, 1)
        }
    }
}
''')
    command = ["swift", "test", "--package-path", tmp, "--jobs", "1"]
    for mode, method in (([], "testFirstLaunch"), (["--skip-build"], "testRelaunch")):
        result = subprocess.run(command + mode + ["--filter", "HomeRelaunchTests/" + method], timeout=240,
                                stdout=subprocess.PIPE, text=True)
        print(result.stdout)
        result.check_returncode()
        assert method in result.stdout and (suite / "pid").is_file()
