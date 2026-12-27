import AVFoundation
import XCTest
@testable import Sonar

@MainActor
final class TimelineWaveformTests: XCTestCase {
    private func folder() throws -> URL {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir
    }

    private func write(_ url: URL, frames: Int = 96_013, channels: AVAudioChannelCount = 2, scale: Float = 1) throws {
        let format = try XCTUnwrap(AVAudioFormat(standardFormatWithSampleRate: 48_000, channels: channels))
        let buffer = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(frames)))
        buffer.frameLength = AVAudioFrameCount(frames)
        let lanes = try XCTUnwrap(buffer.floatChannelData)
        for i in 0..<frames {
            // Противофаза, атаки по обе стороны блока декодера и последний неполный блок.
            let value = scale * Float((i * 17) % 129) / 1024
            lanes[0][i] = i == 4095 ? -0.5 * scale : value
            if channels == 2 { lanes[1][i] = i == 4096 ? 0.8 * scale : -lanes[0][i] }
        }
        lanes[Int(channels) - 1][frames - 1] = -0.95 * scale
        var settings = format.settings
        settings[AVLinearPCMIsNonInterleaved] = false
        let file = try AVAudioFile(forWriting: url, settings: settings, commonFormat: .pcmFormatFloat32, interleaved: false)
        try file.write(from: buffer)
    }

    private func snapshot(_ url: URL, owner: String = "A") throws -> TimelineWaveformFile {
        try XCTUnwrap(TimelineWaveformFile(owner: owner, ref: "sc:1", url: url))
    }

    func testEveryColumnMatchesIndependentReadAtDifferentWidths() async throws {
        let dir = try folder()
        defer { try? FileManager.default.removeItem(at: dir) }
        for channels: AVAudioChannelCount in [1, 2] {
            let url = dir.appendingPathComponent("test-\(channels).wav")
            try write(url, channels: channels)
            let source = try snapshot(url)
            let waveform = try await TimelineWaveform.decode(source)
            let map = try XCTUnwrap(waveform)
            let file = try AVAudioFile(forReading: url, commonFormat: .pcmFormatFloat32, interleaved: false)
            // AVAudioFile допускает короткое чтение. Дочитываем весь файл независимо
            // от размера блока основного декодера, иначе пропадает последняя атака.
            let decoded = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: file.processingFormat, frameCapacity: 1861))
            var magnitudes = [Float]()
            while file.framePosition < file.length {
                try file.read(into: decoded)
                let planes = try XCTUnwrap(decoded.floatChannelData)
                guard decoded.frameLength > 0 else { return XCTFail("Unexpected end of WAV") }
                for i in 0..<Int(decoded.frameLength) {
                    magnitudes.append(max(abs(planes[0][i]), abs(planes[Int(channels) - 1][i])))
                }
            }
            let frames = magnitudes.count
            XCTAssertEqual(frames, 96_013)
            XCTAssertEqual(map.peak, 0.95, accuracy: 0.00001)
            for (width, count) in [(1, 1), (12, 8), (97, 64), (256, 128), (390, 256), (840, 512), (1680, 1024), (8000, 4096)] {
                let row = map.peaks(width: Double(width))
                XCTAssertEqual(row.count, count)
                var expected = [Float](repeating: 0, count: count)
                for i in 0..<frames {
                    let bin = i * count / frames
                    expected[bin] = max(expected[bin], magnitudes[i])
                }
                let error = zip(row, expected).reduce(Float.zero) { max($0, abs($1.0 - $1.1)) }
                XCTAssertEqual(error, 0, accuracy: 0.000001, "width \(width), channels \(channels)")
            }
            XCTAssertTrue(map.peaks(width: 0).isEmpty)
            XCTAssertTrue(map.peaks(width: .nan).isEmpty)
        }
    }

    func testCacheFollowsPhysicalFileAndOwnerAndNeverReturnsDeletedData() async throws {
        let dir = try folder()
        defer { try? FileManager.default.removeItem(at: dir) }
        let url = dir.appendingPathComponent("current.wav")
        try write(url)
        let cache = TimelineWaveformCache()
        let original = try snapshot(url)
        let first = await cache.waveform(for: original)
        let hit = await cache.waveform(for: original)
        XCTAssertNotNil(first)
        XCTAssertTrue(first === hit)
        let other = await cache.waveform(for: try snapshot(url, owner: "B"))
        XCTAssertNotNil(other)
        XCTAssertFalse(first === other)
        let replacement = dir.appendingPathComponent("replacement.wav")
        try write(replacement, scale: 0.5)
        try FileManager.default.removeItem(at: url)
        try FileManager.default.moveItem(at: replacement, to: url)
        let invalid = await cache.waveform(for: original)
        XCTAssertNil(invalid)
        let fresh = await cache.waveform(for: try snapshot(url))
        XCTAssertEqual(try XCTUnwrap(fresh).peak, 0.475, accuracy: 0.00001)
        try FileManager.default.removeItem(at: url)
        XCTAssertNil(TimelineWaveformFile(owner: "A", ref: "sc:1", url: url))
    }

    func testCacheEvictsLeastRecentlyUsedMap() async throws {
        let dir = try folder()
        defer { try? FileManager.default.removeItem(at: dir) }
        let cache = TimelineWaveformCache()
        var files: [TimelineWaveformFile] = []
        var maps: [TimelineWaveform] = []
        for index in 0..<25 {
            let url = dir.appendingPathComponent("clip-\(index).wav")
            try write(url, frames: 211)
            let file = try snapshot(url)
            files.append(file)
            if index == 24 {
                let touched = await cache.waveform(for: files[0])
                XCTAssertTrue(touched === maps[0])
            }
            let map = await cache.waveform(for: file)
            maps.append(try XCTUnwrap(map))
        }
        let retained = await cache.waveform(for: files[0])
        XCTAssertTrue(retained === maps[0])
        let removed = await cache.waveform(for: files[1])
        XCTAssertFalse(try XCTUnwrap(removed) === maps[1])
    }

    func testNetworkPartialSymlinkSilenceAndMalformedInputLeaveLine() async throws {
        let dir = try folder()
        defer { try? FileManager.default.removeItem(at: dir) }
        let url = dir.appendingPathComponent("silent.wav")
        try write(url, scale: 0)
        let link = dir.appendingPathComponent("symlink.wav")
        try FileManager.default.createSymbolicLink(at: link, withDestinationURL: url)
        let partial = dir.appendingPathComponent("unfinished.part")
        try Data([1, 2]).write(to: partial)
        for rejected in [link, partial, try XCTUnwrap(URL(string: "https://example.invalid/a.wav")),
                         try XCTUnwrap(URL(string: "file://example.invalid/a.wav"))] {
            XCTAssertNil(TimelineWaveformFile(owner: "A", ref: "sc:1", url: rejected))
        }
        let cache = TimelineWaveformCache()
        let silence = await cache.waveform(for: try snapshot(url))
        XCTAssertNil(silence)
        try Data("not audio".utf8).write(to: url, options: .atomic)
        let malformed = await cache.waveform(for: try snapshot(url))
        XCTAssertNil(malformed)
    }

    func testCancellationAndSubMillisecondClip() async throws {
        let dir = try folder()
        defer { try? FileManager.default.removeItem(at: dir) }
        let url = dir.appendingPathComponent("short.wav")
        try write(url, frames: 17)
        let cache = TimelineWaveformCache()
        let file = try snapshot(url)
        let work = Task { @MainActor in await cache.waveform(for: file) }
        work.cancel()
        let cancelled = await work.value
        XCTAssertNil(cancelled)
        let result = await cache.waveform(for: file)
        let map = try XCTUnwrap(result)
        XCTAssertEqual(map.peaks(width: 320).count, 16)
        XCTAssertEqual(map.peaks(width: 320).last, map.peak)
    }
}
