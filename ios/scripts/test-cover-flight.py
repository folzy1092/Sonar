#!/usr/bin/env python3
"""H07. SwiftUI на Mac. Кэш в памяти, реальные рамки, быстрый второй переход, отмена и устаревший трек."""
from pathlib import Path
import subprocess
import tempfile

ios = Path(__file__).resolve().parents[1]
player = ios / "Sonar/Features/Player"
layer = (player / "CoverFlightLayer.swift").read_text()
assert ".environment(\\.coverTransit, allowed ? transit : nil)" in layer
assert "enabled && !reduced && phase == .active" in layer
assert "transit.frame(value ? .mini : .player, ref: track.ref)" in layer
assert "to: value ? .player : .mini" in layer
assert "transit?.cancel()" in (player / "MiniPlayer.swift").read_text()
assert "transit?.cancel()" in (player / "FullPlayerView.swift").read_text()
swift = layer[:layer.index("struct CoverFlightLayer:")] + layer[layer.index("private struct CoverFlightOverlay:"):]
swift = swift.replace("UIImage", "NSImage").replace("Image(uiImage:", "Image(nsImage:")
swift += """
struct Track {
    let ref: String
    let coverURL: String?
}
enum CoverImage {
    static let rowPx = 88
    static func source(_ input: String?) -> URL? { input.map { URL(fileURLWithPath: $0) } }
}
enum CoverSize {
    static func neededPx(_ size: CGFloat, scale: CGFloat) -> Int { Int(size * scale) }
}
@MainActor final class ImageLoader {
    static let shared = ImageLoader()
    var image: NSImage?
    func cached(_ url: URL, px: Int) -> NSImage? { image }
}
struct Mock: View {
    let transit: CoverTransit
    let width: CGFloat
    var body: some View {
        VStack {
            Color.indigo.frame(width: width - 40, height: width - 40)
                .coverDestination(.player, ref: "sc:a", radius: 22)
            Spacer()
            Color.indigo.frame(width: 40, height: 40)
                .coverDestination(.mini, ref: "sc:a", radius: 20, inset: 4.5)
        }
        .frame(width: width, height: max(740,width+80))
        .environment(\\.coverTransit, transit)
    }
}
@main struct Check {
    @MainActor static func main() {
        _ = NSApplication.shared
        let transit = CoverTransit()
        let host = NSHostingView(rootView: Mock(transit: transit, width: 320))
        let key = CoverFlight.Key(ref: "sc:a", generation: 1)
        let source = CoverFlight.Frame(rect: CGRect(x: 20, y: 40, width: 44, height: 44), radius: 8)
        precondition(CoverFlight(key: key, from: source, to: .mini, now: 0, enabled: false) == nil)
        for width: CGFloat in [320,390,768,1024] {
            host.rootView = Mock(transit: transit, width: width)
            host.setFrameSize(NSSize(width: width, height: max(740,width+80)))
            host.layoutSubtreeIfNeeded()
            _ = host.fittingSize
            RunLoop.main.run(until: Date().addingTimeInterval(0.03))
            let screen = CGRect(x: 0, y: 0, width: width, height: max(740,width+80))
            transit.viewport = screen
            guard let mini = transit.frame(.mini, ref: key.ref), let full = transit.frame(.player, ref: key.ref) else {
                fatalError("missing endpoint")
            }
            precondition(mini.rect.width == 31 && full.rect.width == width-40)
            let track = Track(ref: key.ref, coverURL: "test.png")
            ImageLoader.shared.image = nil
            transit.start(track, generation: 1, from: source, to: .mini, scale: 2)
            precondition(transit.active == nil)
            ImageLoader.shared.image = NSImage(size: .init(width: 44,height: 44))
            let row = CoverPosition()
            row.move(to: source.rect)
            transit.start(track, generation: 1, from: source, to: .mini, scale: 2)
            row.watch(transit)
            row.move(to: source.rect.offsetBy(dx: 0, dy: 4))
            precondition(transit.active != nil)
            row.move(to: source.rect.offsetBy(dx: 0, dy: 16))
            precondition(transit.active == nil)
            for _ in 0..<100 {
                transit.start(track, generation: 1, from: source, to: .mini, scale: 2)
                let first = transit.active!.flight
                let middle = first.sample(at: first.began+0.13, key: key, landing: mini, viewport: screen)!
                precondition(abs(middle.frame.rect.width - 37.5) < 0.001)
                precondition(first.sample(at: first.began+0.13, key: .init(ref: key.ref, generation: 2),
                                          landing: mini, viewport: screen) == nil)
                precondition(first.sample(at: first.began+0.13, key: key, landing: nil, viewport: screen) == nil)
                transit.start(track, generation: 1, from: mini, to: .player, scale: 2)
                let second = transit.active!.flight
                let expected = first.sample(at: second.began, key: key, landing: mini, viewport: screen)!
                precondition(second.origin == expected.frame)
                let final = second.sample(at: second.began+0.3399, key: key, landing: full, viewport: screen)!
                precondition(abs(final.frame.rect.width - full.rect.width) < 0.001 && final.opacity < 0.001)
                precondition(second.sample(at: second.began+0.35, key: key, landing: full, viewport: screen) == nil)
                transit.cancel()
                transit.start(track, generation: 1, from: full, to: .mini, scale: 2)
                let closing = transit.active!.flight
                precondition(closing.target == .mini && closing.origin == full)
                let closeEnd = closing.began + closing.duration
                let back = closing.sample(at: closeEnd - 0.0001, key: key, landing: mini, viewport: screen)!
                precondition(abs(back.frame.rect.width - mini.rect.width) < 0.001 && back.opacity < 0.003)
                precondition(closing.sample(at: closeEnd + 0.01, key: key, landing: mini, viewport: screen) == nil)
                transit.cancel()
                precondition(transit.active == nil)
            }
        }
        print("H07: 4 sizes, 400 consecutive handovers and gesture cancellations, stale generations and absent artwork")
    }
}
"""
with tempfile.TemporaryDirectory(prefix="sonar-cover-flight-") as tmp:
    path = Path(tmp) / "Host.swift"
    path.write_text(swift)
    exe = Path(tmp) / "cover-host"
    subprocess.run(["swiftc", "-swift-version", "6", "-parse-as-library", player / "CoverFlight.swift", path, "-o", exe],
                   check=True, timeout=180)
    subprocess.run([exe], check=True, timeout=40)
