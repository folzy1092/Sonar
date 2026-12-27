#!/usr/bin/env python3
"""O02. HLS без сети. Поздний ответ возвращает данные даже после отмены загрузки."""
from pathlib import Path
import subprocess
import tempfile

root = Path(__file__).resolve().parents[1] / "Sonar" / "Core"
shared = (root / "Providers/MusicCore+Shared.swift").read_text()
plan = (root / "Storage/DownloadPlan.swift").read_text()
start = plan.index("enum HLSPlaylist:")
parser = plan[start:plan.index("\n}", start) + 2]
fetch = shared[shared.index("    func fetch(_ source: DownloadSource"):shared.index("    func fetch(_ url: URL")]
stitch = shared[shared.index("    private static func playlist("):shared.index("\nextension Converter")]
swift = r'''
import Foundation
import os
enum SettingValue: Codable { case bool(Bool) }
struct DownloadSource: Sendable { let url: URL; let isHLS = true }
struct ServiceError: Error { let message: String }
struct State {
    let fmp4: Bool
    let stop: Int
    var calls = 0
}
enum Fixture {
    static let state = OSAllocatedUnfairLock(initialState: State(fmp4: false, stop: 0))
    static func step() {
        if state.withLock({ $0.calls += 1; return $0.calls == $0.stop }) {
            OfflineFlag.set(true)
            OfflineFlag.set(false)
        }
    }
}
enum HTTP {
    static func data(_ request: URLRequest, service: String) async throws -> Data {
        Fixture.step()
        if request.url!.lastPathComponent == "master" {
            return Data("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nvariant.m3u8".utf8)
        }
        let body = Fixture.state.withLock { $0.fmp4 }
            ? "#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\nfirst.m4s\nsecond.m4s"
            : "#EXTM3U\nfirst.mp3\nsecond.mp3"
        return Data(body.utf8)
    }
}
struct FileDownloader {
    static let segments = FileDownloader()
    func download(_ request: URLRequest, to file: URL, maxBytes: Int64?,
                  progress: @escaping @Sendable (Double) -> Void) async throws {
        let id = request.url!.deletingPathExtension().lastPathComponent
        try Data([["init": UInt8(0), "first": 1, "second": 2][id]!]).write(to: file)
        Fixture.step()
        progress(1)
    }
}
''' + parser + r'''
struct CoreDownloadFetcher: Sendable {
    var maxBytes: Int64? = nil
    private static func request(_ url: URL) -> URLRequest { URLRequest(url: url) }
    func fetch(_ url: URL, to: URL, progress: @escaping @Sendable (Double) -> Void) async throws { fatalError() }
''' + fetch + stitch + r'''
@main struct Probe {
    static func main() async throws {
        let root = URL(fileURLWithPath: CommandLine.arguments[1])
        let file = root.appendingPathComponent("result")
        let source = DownloadSource(url: URL(string: "https://unit.invalid/master")!)
        for fmp4 in [false, true] {
            let count = fmp4 ? 5 : 4
            for stop in 0...count {
                Fixture.state.withLock { $0 = State(fmp4: fmp4, stop: stop) }
                do {
                    try await CoreDownloadFetcher().fetch(source, to: file) { _ in }
                    let bytes = try Data(contentsOf: file)
                    precondition(stop == 0 && bytes == (fmp4 ? Data([0,1,2]) : Data([1,2])))
                    try FileManager.default.removeItem(at: file)
                } catch is CancellationError {
                    precondition(stop != 0)
                }
                let files = try FileManager.default.contentsOfDirectory(atPath: root.path)
                precondition(files.isEmpty && Fixture.state.withLock { $0.calls } == (stop == 0 ? count : stop))
            }
        }
        let (events, ready) = AsyncStream.makeStream(of: Int.self)
        let task = Task {
            try await OfflineFlag.online(at: OfflineFlag.revision) {
                ready.yield(1)
                try await Task.sleep(for: .seconds(60))
            }
        }
        for await _ in events { break }
        OfflineFlag.set(true)
        OfflineFlag.set(false)
        do { try await task.value; fatalError() } catch is CancellationError {}
        print("O02: 9 interrupted HLS stages, 2 complete files, suspended transport cancelled")
    }
}
'''
with tempfile.TemporaryDirectory(prefix="sonar-hls-") as temp:
    directory = Path(temp)
    (directory / "files").mkdir()
    (directory / "probe.swift").write_text(swift)
    subprocess.run(["swiftc", "-swift-version", "6", "-parse-as-library", root / "Offline/OfflineFlag.swift",
                    directory / "probe.swift", "-o", directory / "probe"], check=True)
    subprocess.run([directory / "probe", directory / "files"], check=True, timeout=12)
