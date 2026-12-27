import AVFoundation
import Foundation
import XCTest
@testable import Sonar

// Файлы анализа сведения (docs/BLEND.md §4.1): разные ref — разные имена, запись читается обратно, чужой ref в
// файле не подхватывается, сведение LRLR в моно, откуда брать звук (HLS SoundCloud — склейкой), предел длины.

final class BlendAnalysisStoreTests: XCTestCase {
    private func sample(_ ref: String) -> BlendAnalysis {
        BlendAnalysis(
            version: blendAnalysisVersion, ref: ref, durationMs: 180_000, startMs: 120, endMs: 179_500,
            bpm: 124, bpmConf: 0.8, beatMs: 60000.0 / 124, firstBeatMs: 120, downbeat: 0, gridStable: true,
            key: 9, keyConf: 0.6, loudness: -9.5, localLufs: Array(repeating: -9.5, count: 180),
            bars: BlendBars(energy: [0.2, 0.9], low: [0.1, 0.8], mid: [0.3, 0.5], onsets: [0.4, 0.7], kicks: [0, 65535], highAttack: [0.2, 0.7]),
            phrases: [BlendPhrase(bar: 0, kind: .intro), BlendPhrase(bar: 1, kind: .drop)]
        )
    }

    private func tempDir() -> URL {
        FileManager.default.temporaryDirectory.appendingPathComponent("blend-analysis-\(UUID().uuidString)", isDirectory: true)
    }

    func testNamesAreSafeAndDistinct() {
        let a = BlendAnalysisFiles.name("sc:1")
        let b = BlendAnalysisFiles.name("sc_1")
        let c = BlendAnalysisFiles.name("local:/a/b.mp3")
        XCTAssertNotEqual(a, b)
        XCTAssertFalse(c.dropLast(5).contains("/"))
        XCTAssertFalse(a.contains(":"))
        XCTAssertTrue(a.hasSuffix(".json"))
    }

    func testWriteThenRead() {
        let dir = tempDir()
        defer { BlendAnalysisFiles.clear(in: dir) }
        XCTAssertTrue(BlendAnalysisFiles.write(sample("sc:1"), in: dir))
        XCTAssertTrue(BlendAnalysisFiles.write(sample("ym:2"), in: dir))
        let found = BlendAnalysisFiles.read(["sc:1", "ym:2", "vk:3"], in: dir)
        XCTAssertEqual(found["sc:1"], sample("sc:1"))
        XCTAssertEqual(found["ym:2"], sample("ym:2"))
        XCTAssertNil(found["vk:3"])
    }

    func testUnknownKeyAndLocalWindowsAcrossMapVersions() throws {
        let dir = tempDir()
        defer { BlendAnalysisFiles.clear(in: dir) }
        var a = sample("sc:1")
        a.key = nil
        a.keyConf = 0
        let file = dir.appendingPathComponent(BlendAnalysisFiles.name(a.ref))
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        // В версии 1 и ранней версии 2 Swift опускал неизвестный key.
        for version in [1, 2] {
            var old = a
            old.version = version
            if version == 1 { old.bars.kicks = nil }
            try JSONEncoder().encode(old).write(to: file)
            XCTAssertEqual(BlendAnalysisFiles.read([a.ref], in: dir)[a.ref], old)
        }
        a.bars.localKey = [-1, 23]
        XCTAssertFalse(BlendAnalysisFiles.write(a, in: dir))
        a.bars.localKeyConf = [0, 100]
        XCTAssertTrue(BlendAnalysisFiles.write(a, in: dir))
        let obj = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(contentsOf: file)) as? [String: Any])
        XCTAssertTrue(obj["key"] is NSNull)
        XCTAssertEqual(BlendAnalysisFiles.read([a.ref], in: dir)[a.ref], a)
        for keys in [[-2, 23], [0, 24], [0]] {
            a.bars.localKey = keys
            XCTAssertFalse(BlendAnalysisFiles.write(a, in: dir))
        }
        a.bars.localKey = [-1, 23]
        for conf in [[-1, 100], [0, 101], [0]] {
            a.bars.localKeyConf = conf
            XCTAssertFalse(BlendAnalysisFiles.write(a, in: dir))
        }
    }

    func testOptionalSectionsUseExactlyThePhraseBoundaries() throws {
        let dir = tempDir()
        defer { BlendAnalysisFiles.clear(in: dir) }
        var a = sample("sc:1")
        XCTAssertTrue(BlendAnalysisFiles.write(a, in: dir))
        XCTAssertNil(BlendAnalysisFiles.read([a.ref], in: dir)[a.ref]?.sections)
        let first = BlendSection(bar: 0, role: .verse, confidence: 0.9)
        let second = BlendSection(bar: 1, role: .pause, confidence: 0.7)
        a.sections = [first, second]
        XCTAssertTrue(BlendAnalysisFiles.write(a, in: dir))
        XCTAssertEqual(BlendAnalysisFiles.read([a.ref], in: dir)[a.ref], a)
        let file = dir.appendingPathComponent(BlendAnalysisFiles.name(a.ref))
        XCTAssertTrue(try String(contentsOf: file, encoding: .utf8).contains("\"break\""))
        for invalid in [[first], [second, first], [first, .init(bar: 1, role: .intro, confidence: 1.01)]] {
            a.sections = invalid
            try JSONEncoder().encode(a).write(to: file)
            XCTAssertTrue(BlendAnalysisFiles.read([a.ref], in: dir).isEmpty)
        }
    }

    func testForeignRefInFileIgnored() throws {
        let dir = tempDir()
        defer { BlendAnalysisFiles.clear(in: dir) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let data = try JSONEncoder().encode(sample("ym:9"))
        try data.write(to: dir.appendingPathComponent(BlendAnalysisFiles.name("sc:1")))
        XCTAssertTrue(BlendAnalysisFiles.read(["sc:1"], in: dir).isEmpty)
    }

    func testMapVersionsAndIncompleteFiles() throws {
        let dir = tempDir()
        defer { BlendAnalysisFiles.clear(in: dir) }
        let ref = "sc:1"
        let path = dir.appendingPathComponent(BlendAnalysisFiles.name(ref))
        var old = sample(ref)
        old.version = 1
        old.bars.kicks = nil
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let bytes = try JSONEncoder().encode(old)
        try bytes.write(to: path)
        XCTAssertEqual(BlendAnalysisFiles.read([ref], in: dir)[ref], old)

        var invalid = sample(ref)
        invalid.bars.kicks = nil
        XCTAssertFalse(BlendAnalysisFiles.write(invalid, in: dir))
        XCTAssertEqual(try Data(contentsOf: path), bytes)
        func reject(_ a: BlendAnalysis, line: UInt = #line) throws {
            try JSONEncoder().encode(a).write(to: path)
            XCTAssertTrue(BlendAnalysisFiles.read([ref], in: dir).isEmpty, line: line)
        }
        try reject(invalid)
        for masks in [[0], [0, 1, 2], [0, 65536], [-1, 0]] {
            invalid.bars.kicks = masks
            try reject(invalid)
        }
        invalid = sample(ref)
        invalid.bars.mid.removeLast()
        try reject(invalid)
        invalid = sample(ref)
        invalid.localLufs = []
        try reject(invalid)
        invalid = sample(ref)
        invalid.bars.highAttack = [-0.1, 1]
        try reject(invalid)
        invalid = sample(ref)
        invalid.version = blendAnalysisVersion + 1
        try reject(invalid)
        invalid = sample(ref)
        invalid.bpm = .greatestFiniteMagnitude
        try reject(invalid)
        invalid = sample(ref)
        invalid.bars.pulse = [-1, 100]
        try reject(invalid)
        invalid.bars.accents = [0, 15]
        XCTAssertTrue(BlendAnalysisFiles.write(invalid, in: dir))
        XCTAssertEqual(BlendAnalysisFiles.read([ref], in: dir)[ref], invalid)
        for pulse in [[-2, 100], [0, 101], [99]] {
            invalid.bars.pulse = pulse
            try reject(invalid)
        }
        invalid.bars.pulse = [0, 100]
        for accents in [[0, 16], [-1, 1], [1]] {
            invalid.bars.accents = accents
            try reject(invalid)
        }
        var obj = try XCTUnwrap(JSONSerialization.jsonObject(with: bytes) as? [String: Any])
        obj["version"] = 2
        var bars = try XCTUnwrap(obj["bars"] as? [String: Any])
        bars["kicks"] = [0.5, 1]
        obj["bars"] = bars
        try JSONSerialization.data(withJSONObject: obj).write(to: path)
        XCTAssertTrue(BlendAnalysisFiles.read([ref], in: dir).isEmpty)
        try bytes.dropLast().write(to: path)
        XCTAssertTrue(BlendAnalysisFiles.read([ref], in: dir).isEmpty)
    }

    @MainActor
    func testFileQueueKeepsLegacyUntilAtomicReplacement() throws {
        let dir = tempDir()
        defer { BlendAnalysisFiles.clear(in: dir) }
        let ref = "sc:1"
        let current = sample(ref)
        var old = current
        old.version = 1
        old.bars.kicks = nil
        XCTAssertTrue(BlendAnalysisFiles.write(old, in: dir))
        var complete: (@MainActor (Result<BlendAnalysis, Error>) -> Void)?
        let q = BlendAnalyzeQueue(deps: BlendAnalyzeDeps(
            load: { refs, _, done in done(BlendAnalysisFiles.read(refs, in: dir)) },
            compute: { _, _, done in complete = done },
            save: { map, _, done in
                XCTAssertTrue(BlendAnalysisFiles.write(map, in: dir))
                done()
            }
        ))
        q.request(ref)
        XCTAssertEqual(q.peek(ref), old)
        var incomplete = current
        incomplete.bars.kicks = [1]
        complete?(.success(incomplete))
        XCTAssertEqual(BlendAnalysisFiles.read([ref], in: dir)[ref], old)
        XCTAssertEqual(q.peek(ref), old)
        q.forgetFailures()
        q.request(ref)
        complete?(.success(current))
        XCTAssertEqual(q.peek(ref), current)
        XCTAssertEqual(BlendAnalysisFiles.read([ref], in: dir)[ref], current)
    }

    func testMonoDropsUnpairedTail() {
        var mono: [Float] = [9]
        BlendAnalysisStore.appendMono([1, 2, 3, 4, 5], to: &mono)
        XCTAssertEqual(mono, [9, 1.5, 3.5])
    }

    @MainActor
    func testNativeFileAnalysisAndCancelledFileWrite() async throws {
        let dir = tempDir()
        defer { BlendAnalysisFiles.clear(in: dir) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let file = dir.appendingPathComponent("synthetic.wav")
        do {
            let rate = BlendAnalyzer.sampleRate
            let fmt = try XCTUnwrap(AVAudioFormat(standardFormatWithSampleRate: Double(rate), channels: 2))
            let count = AVAudioFrameCount(rate * 4)
            let buffer = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: fmt, frameCapacity: count))
            buffer.frameLength = count
            let channels = try XCTUnwrap(buffer.floatChannelData)
            for i in 0..<Int(count) {
                let pulse = Float(0.5 * sin(2 * Double.pi * 75 * Double(i) / Double(rate)))
                channels[0][i] = pulse
                channels[1][i] = pulse / 2
            }
            let writer = try AVAudioFile(forWriting: file, settings: fmt.settings)
            try writer.write(from: buffer)
        }
        let a = try await BlendAnalysisStore.analyze(file: file, ref: "fixture")
        XCTAssertEqual(a.durationMs, 4000, accuracy: 2)
        XCTAssertTrue(a.usable(for: "fixture"))
        let cancelled = await Task.detached {
            withUnsafeCurrentTask { $0?.cancel() }
            do {
                _ = try await BlendAnalysisStore.analyze(file: file, ref: "fixture")
                return false
            } catch is CancellationError {
                return !BlendAnalysisFiles.write(a, in: dir)
            } catch { return false }
        }.value
        XCTAssertTrue(cancelled)
        XCTAssertTrue(BlendAnalysisFiles.read(["fixture"], in: dir).isEmpty)
    }

    func testFetchRoutesBySource() {
        let web = URL(string: "https://cdn.example/a.mp3")!
        let file = URL(fileURLWithPath: "/tmp/a.mp3")
        let playlist = URL(string: "https://cf-hls-media.sndcdn.com/playlist/a.m3u8")!
        XCTAssertEqual(BlendAnalysisFetch.of(.file(url: web, quality: "MP3 320"), ref: "ym:1"), .direct(web))
        XCTAssertEqual(BlendAnalysisFetch.of(.file(url: file, quality: "MP3"), ref: "sc:1"), .local(file))
        XCTAssertEqual(BlendAnalysisFetch.of(.hls(url: playlist, quality: "AAC 160"), ref: "sc:1"), .stitch)
        XCTAssertEqual(BlendAnalysisFetch.of(.hls(url: playlist, quality: "HLS"), ref: "vk:1_2"), .unsupported)
    }

    func testLongMixIsSkipped() {
        XCTAssertFalse(BlendAnalysisFiles.isTooLong(0))
        XCTAssertFalse(BlendAnalysisFiles.isTooLong(BlendAnalysisFiles.maxDurationMs))
        XCTAssertTrue(BlendAnalysisFiles.isTooLong(BlendAnalysisFiles.maxDurationMs + 1))
    }
}
