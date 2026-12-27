#!/usr/bin/env python3
"""U01. Настоящая публикация NowPlaying с управляемой загрузкой без сети и устройства."""
from pathlib import Path
import subprocess
import tempfile

playback = Path(__file__).resolve().parents[1] / "Sonar/Playback"
source = (playback / "PlaybackEngine.swift").read_text().split("final class NowPlaying {", 1)[1]
methods = source[source.index("    func update() {"):source.index("    /// Вне главного актора:")]
members = source[source.index("    private unowned let engine"):source.index("    init(engine:")]
swift = r"""
import Foundation
import MediaPlayer
struct Track {
    let ref: String
    var coverURL: String?
    var title: String { ref }
    let artist = "artist"
    var album: Album? { nil }
}
struct Album { let title: String }
typealias MPMediaItemArtwork = String
struct UIImage {
    let data: Data
    init?(data: Data) { self.data = data }
}
@MainActor final class CoverDecoder {
    static let shared = CoverDecoder()
    static let artworkPixels = 1024
    var waiting: CheckedContinuation<Void, Never>?
    func image(_ data: Data?, px: Int, maximum: Int) async -> UIImage? {
        precondition(px == 1024 && maximum == 1024)
        if data == Data("stale decode".utf8) {
            await withCheckedContinuation { waiting = $0 }
        }
        return data.flatMap(UIImage.init(data:))
    }
}
@MainActor final class MPNowPlayingInfoCenter {
    static let instance = MPNowPlayingInfoCenter()
    static func `default`() -> MPNowPlayingInfoCenter { instance }
    var nowPlayingInfo: [String: Any]?
    var playbackState = MPNowPlayingPlaybackState.stopped
}
@MainActor final class BackgroundHold {
    static let shared = BackgroundHold()
    var count = 0
    func begin(_ name: String) -> Int { count += 1; return count }
    func end(_ id: Int) { count -= 1 }
}
enum Net { static func configuration() -> Bool { true } }
@MainActor final class URLSession {
    init(configuration: Bool) {}
    static var pending: [CheckedContinuation<(Data, Int), Never>] = []
    func data(from url: URL) async throws -> (Data, Int) {
        await withCheckedContinuation { Self.pending.append($0) }
    }
    static func answer(_ n: Int, _ text: String) { pending[n].resume(returning: (Data(text.utf8), 200)) }
}
@MainActor final class PlaybackEngine {
    var current: Track?
    var duration = 180.0, position = 0.0, inRoom = false, displayRate: Float = 1
    var playbackPresentation = PlaybackPresentationSnapshot(
        transport: .playing, hasOwner: true, failed: false, elapsed: 143.7, heardRate: 1, targetRate: 1)
}
@MainActor final class NowPlaying {
    init(engine: PlaybackEngine) { self.engine = engine }
    static func artwork(_ image: UIImage) -> String { String(decoding: image.data, as: UTF8.self) }
""" + members + methods + r"""
}
@MainActor func wait(_ test: () -> Bool) async {
    for _ in 0..<2000 { if test() { return }; await Task.yield() }
    fatalError("timeout")
}
@main struct Check {
    @MainActor static func main() async {
        let engine = PlaybackEngine(), center = MPNowPlayingInfoCenter.default()
        let controller = NowPlaying(engine: engine)
        let a = Track(ref: "A", coverURL: "fixture:a")
        let b = Track(ref: "B", coverURL: "fixture:b")
        func art() -> String? { center.nowPlayingInfo?[MPMediaItemPropertyArtwork] as? String }
        func elapsed() -> Double? { center.nowPlayingInfo?[MPNowPlayingInfoPropertyElapsedPlaybackTime] as? Double }
        func rate() -> Double? { center.nowPlayingInfo?[MPNowPlayingInfoPropertyPlaybackRate] as? Double }
        engine.current = a
        controller.update(artworkFor: a)
        await wait { URLSession.pending.count == 1 }
        URLSession.answer(0, "A")
        await wait { art() == "A" }
        precondition(elapsed() == 143.7)
        controller.update(artworkFor: a, force: true)
        await wait { URLSession.pending.count == 2 }
        engine.current = b
        let cue = PlaybackPresentationSnapshot(transport: .playing, hasOwner: true, failed: false,
            elapsed: 21.03, heardRate: 0.935, targetRate: 1)
        engine.playbackPresentation = cue.selected(autoplay: true, seeking: false, fallback: 0)
        controller.update()
        precondition(art() == nil && elapsed() == 21.03 && rate() == Double(Float(0.935)))
        controller.update(artworkFor: b)
        await wait { URLSession.pending.count == 3 }
        URLSession.answer(2, "B")
        await wait { art() == "B" }
        engine.playbackPresentation = cue.selected(autoplay: true, seeking: true, fallback: 86)
        controller.update()
        precondition(elapsed() == 86 && rate() == 0)
        engine.playbackPresentation = cue.selected(autoplay: false, seeking: false, fallback: 0)
        controller.update()
        precondition(elapsed() == 21.03 && rate() == 0 && center.playbackState == .paused)
        engine.current = a
        controller.update(artworkFor: a)
        await wait { URLSession.pending.count == 4 }
        URLSession.answer(3, "new A")
        await wait { art() == "new A" }
        URLSession.answer(1, "stale A")
        await wait { BackgroundHold.shared.count == 0 }
        precondition(art() == "new A")
        controller.update(artworkFor: a, force: true)
        await wait { URLSession.pending.count == 5 }
        URLSession.answer(4, "stale decode")
        await wait { CoverDecoder.shared.waiting != nil }
        engine.current = b
        controller.update(artworkFor: b)
        await wait { URLSession.pending.count == 6 }
        URLSession.answer(5, "latest B")
        await wait { art() == "latest B" }
        CoverDecoder.shared.waiting?.resume()
        CoverDecoder.shared.waiting = nil
        await wait { BackgroundHold.shared.count == 0 }
        precondition(art() == "latest B")
        engine.current = nil
        controller.update()
        precondition(center.nowPlayingInfo == nil && center.playbackState == .stopped)
        print("PASS A → B cue, seek, pause, A → B → A delayed artwork, A → B late decode, stop")
    }
}
"""

with tempfile.TemporaryDirectory() as tmp:
    harness = Path(tmp) / "Harness.swift"
    harness.write_text(swift)
    out = Path(tmp) / "check"
    subprocess.run(["xcrun", "swiftc", "-swift-version", "6", harness,
                    playback / "PlaybackPresentationSnapshot.swift", playback / "LockScreenClock.swift",
                    "-o", out], check=True)
    subprocess.run([out], check=True)
