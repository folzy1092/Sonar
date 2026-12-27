#!/usr/bin/env python3
"""I08. Хранилище на диске, привязка по версии и проверка допуска перед перемоткой без запуска транспорта."""
from pathlib import Path
import shutil
import subprocess
import tempfile

ios = Path(__file__).resolve().parents[1]
source = (ios / "Sonar/Playback/PlaybackEngine.swift").read_text()
access = source[source.index("    struct BookmarkSource:"):source.index("    var shareableMoment:")]
helpers = (ios / "SonarTests/TestSupport.swift").read_text()
with tempfile.TemporaryDirectory(prefix="sonar-moments-") as folder:
    root = Path(folder)
    src = root / "Sources/Sonar"
    tests = root / "Tests/SonarTests"
    src.mkdir(parents=True)
    tests.mkdir(parents=True)
    (root / "Package.swift").write_text("""// swift-tools-version: 6.0
import PackageDescription
let package = Package(name:"MomentsHost",platforms:[.macOS(.v15)],targets:[
    .target(name:"Sonar"), .testTarget(name:"SonarTests",dependencies:["Sonar"])])
""")
    shutil.copy(ios / "Sonar/Core/Library/TrackBookmarks.swift", src)
    shutil.copy(ios / "Sonar/Core/Account/PrivateSession.swift", src)
    shutil.copy(ios / "SonarTests/TrackBookmarksTests.swift", tests)
    (tests / "EngineTests.swift").write_text("""import Foundation
import XCTest
@testable import Sonar
""" + helpers[helpers.index("func tempDirectory"):helpers.index("/// Сервисы без сети")] + """
struct ListeningSession: Equatable {
    enum Owner { case guest, account, unverified }
    var owner = Owner.account
    @MainActor static var current = Self()
}
@MainActor final class Engine {
    struct Track { var ref = "sc:1", artist = "Artist", title = "Name" }
    struct Privacy { var queue: UInt64? = 0 }
    var privacy = Privacy()
    var queueId = 1, order = [1,0], pos = 0, loadToken = 10
    var duration = 42.123
    var current: Track? = Track()
    var canLoopLyrics = true, visiblePlayback = true, playingPreview = false, queueEnded = false
    var provisionalItem: Int?, lastFailedRef: String?
    var servedAlias: (ref: String, via: Track)?
    var allowed = true, intentGeneration = 0
    var moved = [Double]()
    func playlistAllows(_ slot: Int) -> Bool { allowed }
    func seek(to seconds: Double) { moved.append(seconds); intentGeneration += 1 }
""" + access + """
}
@MainActor final class EngineTests: XCTestCase {
    func testBeforeSeek() throws {
        let engine = Engine()
        engine.servedAlias = ("sc:1",Engine.Track(ref:"ym:2"))
        let source = try XCTUnwrap(engine.bookmarkSource)
        XCTAssertEqual(source.recording.ref, "ym:2")
        XCTAssertEqual(source.recording.duration, 42123)
        XCTAssertFalse(engine.seekBookmark(at:42123, source:source))
        engine.pos = 1
        XCTAssertFalse(engine.seekBookmark(at:1, source:source))
        engine.pos = 0
        engine.loadToken += 1
        XCTAssertFalse(engine.seekBookmark(at:1, source:source))
        engine.loadToken -= 1
        engine.allowed = false
        XCTAssertFalse(engine.seekBookmark(at:1, source:source))
        engine.allowed = true
        engine.playingPreview = true
        XCTAssertNil(engine.bookmarkSource)
        engine.playingPreview = false
        ListeningSession.current.owner = .unverified
        XCTAssertNil(engine.bookmarkSource)
        ListeningSession.current.owner = .account
        XCTAssertTrue(engine.moved.isEmpty)
        XCTAssertTrue(engine.seekBookmark(at:42122, source:source))
        XCTAssertEqual(engine.moved, [42.122])
        PrivateSession.shared.set(true)
        XCTAssertNil(engine.bookmarkSource)
        PrivateSession.shared.set(false)
        XCTAssertFalse(engine.seekBookmark(at:2, source:source))
    }
}
""")
    subprocess.run(["swift","test","--package-path",folder,"--jobs","1"],check=True,timeout=240)
