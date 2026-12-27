#!/usr/bin/env python3
"""U05. Настоящие маршруты, разбор, подтверждение, точная позиция. Без сервера и звука."""
from pathlib import Path
import shutil
import subprocess
import tempfile

ios = Path(__file__).resolve().parents[1]
core = ios / "Sonar/Core"
app = ios / "Sonar/App"


def block(source, name, spaces=4):
    start = source.index(' ' * spaces + name)
    end = '\n' + ' ' * spaces + '}'
    return source[start:source.index(end, start) + len(end)] + '\n'


def build(tmp):
    src, tests = tmp / "Sources/Sonar", tmp / "Tests/SonarTests"
    src.mkdir(parents=True)
    tests.mkdir(parents=True)
    (tmp / "Package.swift").write_text("""// swift-tools-version: 6.0
import PackageDescription
let package = Package(name: "Sonar", platforms: [.macOS(.v14)], targets: [
    .target(name:"Sonar"), .testTarget(name:"SonarTests", dependencies:["Sonar"])
])
""")
    shutil.copyfile(ios / "SonarTests/DeepLinkIntentTests.swift", tests / "DeepLinkIntentTests.swift")
    shutil.copyfile(core / "Models/ServiceRegistry.swift", src / "ServiceRegistry.swift")
    shutil.copyfile(app / "PendingDeepLink.swift", src / "PendingDeepLink.swift")
    (src / "DeepLink.swift").write_text((app / "DeepLink.swift").read_text() + """
extension DeepLink {
    @MainActor static func waitForOpening() async { await opening?.value }
}
""")
    engine = (ios / "Sonar/Playback/PlaybackEngine.swift").read_text()
    account = (core / "Account/AccountStore.swift").read_text()
    friends = (core / "Account/Friends.swift").read_text()
    codec = (core / "Share/ShareLinkCodec.swift").read_text()
    dm = (core / "DM/DMCore.swift").read_text()
    code = 'import Foundation\n' + dm[dm.index('struct TrackMoment:'):]
    code += 'enum FriendsCore {\n' + block(friends, 'static func validNick') + block(friends, 'static func cleanNick') + '}\n'
    code += 'enum ListShare {\n' + block((core / "Share/ListShare.swift").read_text(), 'static func code(from input:') + '}\n'
    code += 'enum ShareLinkCodec {\n' + block(codec, 'static func validID') + block(codec, 'static func validCode') + '}\n'
    code += """
enum PlayTarget: String { case liked }
struct RemotePairLink: Equatable { init?(_ url: URL) { return nil } }
@MainActor class RemoteControl { static let shared = RemoteControl(); func pair(_ link: RemotePairLink) {} }
@MainActor enum QuickPlay { static func start(_ target: PlayTarget) async {} }
@MainActor class InstalledBuildAccess { static let shared = InstalledBuildAccess(); var permitsUse = true }
@MainActor class AccountStore {
""" + block(account, 'struct SessionStamp:') + """
    static let shared = AccountStore()
    struct User { let id: String }
    var user: User? = User(id: "A")
    var banned: Bool?
    var sessionStamp = SessionStamp(epoch: 1, serverRevision: 1, base: nil, enabled: true)
    func handleAuthLink(_ code: String) {}
}
struct Track {
    let ref: String
    let durationMs = 180000
    let available = true
}
@MainActor class MusicCore {
    static let shared = MusicCore()
    var duringLookup: (() -> Void)?
    func track(ref: String) async -> Track? { duringLookup?(); return Track(ref: ref) }
}
@MainActor class ReleaseNotifier {
    static let shared = ReleaseNotifier()
    func track(_ ref: String) -> Track? { nil }
}
@MainActor class OfflineMode {
    static let shared = OfflineMode()
    var revision: UInt64 = 1
    var isOn = false
    var availableTracks: [Track] = []
}
func t(_ key: String) -> String { key }
struct ChromeState { let tab = 1 }
@MainActor class Router {
    enum Route: Equatable { case album(ref: String, title: String), user(username: String), sharedList(code: String) }
    var trackMenu: Track?
    var playerOpen = false
    var route: Route?
    var warning: String?
    func showMenu(_ track: Track) { trackMenu = track }
    func say(_ message: String) { warning = message }
    func push(_ route: Route, on: Int, chrome: ChromeState) { self.route = route }
}
@MainActor class PlaybackEngine {
    static let shared = PlaybackEngine()
    struct Playable { var via: String?; var preview = false }
    struct Item {
        var seconds: Double = 180
        var asset: Item { self }
        enum Key { case duration }
        func load(_ key: Key) async throws -> Item { self }
    }
    struct SharedItem {
        let ref: String
        var playable = Playable()
        var item = Item()
        var handoffTime: Double?
        let local = true
        @MainActor
""" + block(engine, 'func positioned(for moment:', 8) + """
    }
    var current: Track?
    var tracks: [Track] = []
    var intentGeneration = 0
    var playbackBlocked = false, sharedSessionProtected = false, playingPreview = false
    var isLoading = false, isPlaying = false
    var servedAlias: String?
    var provisionalItem: Bool?
    var duration = 180.0
    var started: [String] = []
    var position: Double?
    var stream = Playable()
    var media = Item()
    func prepareShared(_ track: Track) async throws -> SharedItem? {
        SharedItem(ref: track.ref, playable: stream, item: media)
    }
    func playShared(_ track: Track, prepared: SharedItem, context: String) async -> Bool {
        started.append(track.ref)
        position = prepared.handoffTime
        current = track
        intentGeneration += 1
        isPlaying = true
        return true
    }
    func userResume() { isPlaying = true }
    func seek(to seconds: Double) { position = seconds; intentGeneration += 1 }
""" + block(engine, 'func seekSharedMoment') + '}\n'
    (src / "Host.swift").write_text(code)
    (tests / "OpeningTests.swift").write_text("""
import XCTest
@testable import Sonar
final class OpeningTests: XCTestCase {
    @MainActor func testRoutesAndLateReplies() async {
        let engine = PlaybackEngine.shared, music = MusicCore.shared
        let account = AccountStore.shared, offline = OfflineMode.shared
        @MainActor func open(_ path: String) async -> Router {
            let router = Router()
            DeepLink.handle(URL(string: "sonar://" + path)!, router: router, chrome: ChromeState())
            await DeepLink.waitForOpening()
            return router
        }
        let album = await open("album/ymalb:30")
        XCTAssertEqual(album.route, .album(ref: "ymalb:30", title: ""))
        let list = await open("playlist/Ab3Cd45")
        XCTAssertEqual(list.route, .sharedList(code: "Ab3Cd45"))
        let user = await open("user/@Alice")
        XCTAssertEqual(user.route, .user(username: "alice"))
        let path = "track/sc:42?at=62500&duration=180000"
        music.duringLookup = { account.sessionStamp = .init(epoch: 3, serverRevision: 1, base: nil, enabled: true) }
        _ = await open(path)
        music.duringLookup = { offline.revision += 1 }
        _ = await open(path)
        music.duringLookup = { engine.intentGeneration += 1 }
        _ = await open(path)
        music.duringLookup = { DeepLink.cancelOpening() }
        _ = await open(path)
        music.duringLookup = nil
        engine.stream.preview = true
        _ = await open(path)
        engine.stream.preview = false
        engine.stream.via = "alternate"
        _ = await open(path)
        engine.stream.via = nil
        for duration in [179.0 - 0.001, 181.001, Double.nan] {
            engine.media.seconds = duration
            _ = await open(path)
        }
        XCTAssertTrue(engine.started.isEmpty)
        engine.media.seconds = 181
        let exact = await open(path)
        XCTAssertTrue(exact.playerOpen)
        XCTAssertEqual(engine.position, 62.5)
        engine.position = 0
        engine.isPlaying = false
        engine.servedAlias = "different"
        _ = await open(path)
        XCTAssertEqual(engine.position, 0)
        XCTAssertFalse(engine.isPlaying)
        engine.servedAlias = nil
        let current = await open(path)
        XCTAssertTrue(current.playerOpen)
        XCTAssertEqual(engine.position, 62.5)
        XCTAssertTrue(engine.isPlaying)
        engine.sharedSessionProtected = true
        let menu = await open("track/ym:12")
        XCTAssertEqual(menu.trackMenu?.ref, "ym:12")
        XCTAssertEqual(engine.started, ["sc:42"])
        engine.sharedSessionProtected = false
        offline.isOn = true
        _ = await open("track/ym:12")
        XCTAssertEqual(engine.started, ["sc:42"])
        offline.availableTracks = [Track(ref: "ym:12")]
        _ = await open("track/ym:12")
        XCTAssertEqual(engine.started, ["sc:42", "ym:12"])
    }
}
""")


if __name__ == '__main__':
    with tempfile.TemporaryDirectory(prefix='sonar-intent-') as tmp:
        build(Path(tmp))
        subprocess.run(['swift', 'test', '--jobs', '1', '--package-path', tmp], check=True, timeout=180)
