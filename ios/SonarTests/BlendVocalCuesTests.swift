import Foundation
import XCTest
@testable import Sonar

/// Общие векторы с Windows (`vocal-cues.test.ts`) и Android: где в треке поют — по синхронному тексту.
final class BlendVocalCuesTests: XCTestCase {
    private struct Fixture: Decodable {
        struct Word: Decodable { let time: Double; let duration: Double; let isBackground: Bool }
        struct Line: Decodable {
            let time: Double?
            let duration: Double
            let text: String
            let isBackground: Bool
            let words: [Word]?
        }
        struct Span: Decodable { let startMs: Double; let endMs: Double; let role: String }
        struct Expected: Decodable { let confidence: Double; let spans: [Span] }
        struct Vector: Decodable {
            let name: String
            let synced: Bool
            let offsetSec: Double
            let durationMs: Double
            let lines: [Line]
            let expected: Expected?
        }
        let cases: [Vector]
    }

    private func load() throws -> Fixture {
        let url = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
            .deletingLastPathComponent().appendingPathComponent("windows/src/player/blend/vocal-cues.fixture.json")
        return try JSONDecoder().decode(Fixture.self, from: Data(contentsOf: url))
    }

    func testSharedVocalCueVectors() throws {
        let fixture = try load()
        XCTAssertFalse(fixture.cases.isEmpty)
        for v in fixture.cases {
            let lines = v.lines.map { l in
                BlendVocalCues.Line(time: l.time ?? .nan, duration: l.duration, text: l.text, isBackground: l.isBackground,
                                    words: (l.words ?? []).map { .init(time: $0.time, duration: $0.duration, isBackground: $0.isBackground) })
            }
            let got = v.synced ? BlendVocalCues.timing(lines: lines, offsetSec: v.offsetSec, durationMs: v.durationMs) : nil
            guard let expected = v.expected else {
                XCTAssertNil(got, v.name)
                continue
            }
            let timing = try XCTUnwrap(got, v.name)
            XCTAssertEqual(timing.confidence, expected.confidence, v.name)
            XCTAssertEqual(timing.spans.count, expected.spans.count, v.name)
            for (s, e) in zip(timing.spans, expected.spans) {
                XCTAssertEqual(s.role.rawValue, e.role, v.name)
                XCTAssertEqual(s.startMs, e.startMs, accuracy: 1e-6, v.name)
                XCTAssertEqual(s.endMs, e.endMs, accuracy: 1e-6, v.name)
            }
        }
    }

    /// Текст телефона (начало и конец) даёт то же, что строки Windows (начало и длительность).
    func testPhoneLyricsMapToTheSameLines() throws {
        let v = try XCTUnwrap(try load().cases.first { $0.name.hasPrefix("Word timing") })
        let lyrics = Lyrics(lines: v.lines.enumerated().map { i, l in
            let start = l.time ?? .nan
            return LyricLine(id: i, start: start, end: start + l.duration, text: l.text,
                             words: (l.words ?? []).map { LyricWord(start: $0.time, end: $0.time + $0.duration, text: "w",
                                                                     isBackground: $0.isBackground) },
                             isBackground: l.isBackground)
        }, synced: true, source: Lyrics.lrclib)
        let timing = try XCTUnwrap(BlendVocalCues.timing(lyrics, offsetSec: v.offsetSec, durationMs: v.durationMs))
        let expected = try XCTUnwrap(v.expected)
        XCTAssertEqual(timing.spans.map(\.startMs), expected.spans.map(\.startMs))
        for (s, e) in zip(timing.spans, expected.spans) { XCTAssertEqual(s.endMs, e.endMs, accuracy: 1e-6) }
        XCTAssertNil(BlendVocalCues.timing(Lyrics(lines: lyrics.lines, synced: false, source: Lyrics.lrclib),
                                           offsetSec: 0, durationMs: v.durationMs))
    }

    func testTokensMatchWindows() {
        XCTAssertEqual(BlendVocalCues.tokens("Ｆｕｌｌ ｗｉｄｔｈ ＬＩＮＥ ２０２４"), ["full", "width", "line", "2024"])
        XCTAssertEqual(BlendVocalCues.tokens("Пам’ятаю, ой-ой!"), ["пам", "ятаю", "ой", "ой"])
        XCTAssertEqual(BlendVocalCues.tokens("…!?"), [])
    }
}
