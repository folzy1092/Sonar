#!/usr/bin/env python3
"""U02. Монитор приложения с подставными маршрутами AVAudioSession."""
from pathlib import Path
import subprocess
import tempfile

source = (Path(__file__).resolve().parents[1] / "Sonar/Playback/PlaybackRoute.swift").read_text()
swift = """
import Foundation
struct AVAudioSessionPortDescription { let portType: AVAudioSession.Port; let uid: String }
struct AVAudioSessionRouteDescription { let outputs: [AVAudioSessionPortDescription] }
struct AVAudioSession {
    struct Port: RawRepresentable, Equatable {
        let rawValue: String
        static let headphones = Self(rawValue: "wired"), bluetoothA2DP = Self(rawValue: "A2DP")
        static let bluetoothHFP = Self(rawValue: "HFP"), bluetoothLE = Self(rawValue: "LE")
        static let airPlay = Self(rawValue: "AirPlay"), builtInSpeaker = Self(rawValue: "speaker")
    }
    let currentRoute: AVAudioSessionRouteDescription
    var sampleRate = 48000.0, outputNumberOfChannels = 2
    var mode = Port(rawValue: "default"), category = Port(rawValue: "playback")
    static func sharedInstance() -> Self { Self(currentRoute: .init(outputs: [])) }
}
""" + source.replace("import AVFoundation", "") + """
typealias Port = AVAudioSession.Port
let sets: [([Port], PlaybackRoute.Family)] = [
    ([.headphones], .wired), ([.bluetoothHFP], .bluetooth), ([.bluetoothA2DP], .bluetooth),
    ([.bluetoothLE], .bluetooth), ([.airPlay], .airPlay), ([.builtInSpeaker], .speaker),
    ([], .other), ([.headphones, .builtInSpeaker], .other), ([.init(rawValue:"unknown")], .other)
]
for (ports, expected) in sets {
    var monitor = PlaybackRoute.Monitor()
    func sample(_ now: Double, _ block: Double, _ id: String = "one", revision: Int = 1,
                generation: Int = 1, hls: Bool = false, playing: Bool = true, external: Bool = false) -> PlaybackRoute.Processing {
        let session = AVAudioSession(currentRoute: .init(outputs: ports.map { .init(portType: $0, uid: id) }))
        let route = monitor.sample(route: SingleOutputRoute(session), revision: revision,
                                   generation: generation, hls: hls, playing: playing, external: external,
                                   block: block, now: now)
        precondition(route.family == expected)
        return route.processing
    }
    precondition(sample(1, 0.95) == .unknown)
    precondition(sample(1.2, 1.1) == (expected == .other ? .unknown : .confirmed))
    precondition(sample(1.21, 1.1, "two") == .unknown)
    precondition(sample(1.22, 1.21, "two", revision: 2) == .unknown)
    precondition(sample(1.23, 1.22, "two", revision: 2, generation: 2) == .unknown)
    precondition(sample(1.24, 1.23, hls: true) == .hls)
    precondition(sample(2, 1.5) == .unknown)
    precondition(sample(2, 2.1) == .unknown)
    precondition(sample(2, 1.9, external: true) == .unknown)
    precondition(sample(2.1, 2.05, playing: false) == .unknown)
}
print("PASS 9 routes, 90 processing checks")
"""
with tempfile.TemporaryDirectory() as folder:
    path = Path(folder) / "route.swift"
    path.write_text(swift)
    subprocess.run(["xcrun", "swift", "-swift-version", "6", path], check=True)
