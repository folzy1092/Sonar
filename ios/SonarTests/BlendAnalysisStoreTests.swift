import Foundation
import XCTest
@testable import Sonar

// Файлы анализа сведения (docs/BLEND.md §4.1): разные ref — разные имена, запись читается обратно, чужой ref в
// файле не подхватывается, разбор LRLR на каналы, откуда брать звук (HLS SoundCloud — склейкой), предел длины.

final class BlendAnalysisStoreTests: XCTestCase {
    private func sample(_ ref: String) -> BlendAnalysis {
        BlendAnalysis(
            version: blendAnalysisVersion, ref: ref, durationMs: 180_000, startMs: 120, endMs: 179_500,
            bpm: 124, bpmConf: 0.8, beatMs: 60000.0 / 124, firstBeatMs: 120, downbeat: 0, gridStable: true,
            key: 9, keyConf: 0.6, loudness: -9.5,
            bars: BlendBars(energy: [0.2, 0.9], low: [0.1, 0.8], mid: [0.3, 0.5], onsets: [0.4, 0.7], kicks: [0, 65535]),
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
        invalid.version = 3
        try reject(invalid)
        invalid = sample(ref)
        invalid.bpm = .greatestFiniteMagnitude
        try reject(invalid)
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
            load: { refs, done in done(BlendAnalysisFiles.read(refs, in: dir)) },
            compute: { _, done in complete = done },
            save: { XCTAssertTrue(BlendAnalysisFiles.write($0, in: dir)) }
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

    func testDeinterleaveDropsUnpairedTail() {
        var left: [Float] = [9]
        var right: [Float] = [8]
        BlendAnalysisStore.deinterleave([1, 2, 3, 4, 5], left: &left, right: &right)
        XCTAssertEqual(left, [9, 1, 3])
        XCTAssertEqual(right, [8, 2, 4])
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
