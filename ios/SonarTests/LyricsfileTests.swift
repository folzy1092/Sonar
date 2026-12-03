import Foundation
import XCTest
@testable import Sonar

/// `lyricsfile` из lrclib → enhanced-LRC, как ПК `lyrics/lyricsfile.rs` (общий пример — фикстура ПК).
final class LyricsfileTests: XCTestCase {
    private struct Fixture: Decodable {
        struct Case: Decodable {
            let name: String
            let lyricsfile: String
            let lrc: String?
        }
        let cases: [Case]
    }

    func testFixtureMatchesPc() throws {
        let url = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
            .appendingPathComponent("../../windows/src-tauri/src/lyrics/lyricsfile.fixture.json")
        guard let data = try? Data(contentsOf: url) else { throw XCTSkip("нет фикстуры ПК рядом с тестами") }
        let fixture = try JSONDecoder().decode(Fixture.self, from: data)
        XCTAssertFalse(fixture.cases.isEmpty)
        for c in fixture.cases { XCTAssertEqual(Lyricsfile.toLRC(c.lyricsfile), c.lrc, c.name) }
    }

    private let words = """
    version: '1.0'
    lines:
    - text: I've been
      start_ms: 27170
      end_ms: 28000
      words:
      - text: 'I''ve '
        start_ms: 27209
      - text: been
        start_ms: 27598
    """

    func testWordsReachParser() {
        let lrc = Lyricsfile.toLRC(words)
        XCTAssertEqual(lrc, "[00:27.209]<00:27.209>I've <00:27.598>been<00:28.000>")
        let lines = LyricsParser.parseLRC(lrc ?? "", trackLength: 0)
        XCTAssertEqual(lines.first?.words.map(\.text), ["I've", "been"])
        XCTAssertEqual(lines.first?.start ?? 0, 27.209, accuracy: 0.001)
    }

    func testRecordPrefersWordSync() {
        let json: JSONValue = .object([
            "trackName": .string("a"), "duration": .double(100), "hasWordSync": .bool(true),
            "lyricsfile": .string(words), "syncedLyrics": .string("[00:27.17]I've been"),
        ])
        let r = Lrclib.Record(json: json)
        XCTAssertTrue(r.wordSynced)
        XCTAssertEqual(r.synced?.hasPrefix("[00:27.209]<"), true)
        let broken = Lrclib.Record(json: .object([
            "trackName": .string("a"), "hasWordSync": .bool(true), "lyricsfile": .string("lines:\n- text: x\n      bad: 1"),
            "syncedLyrics": .string("[00:01.00]x"),
        ]))
        XCTAssertFalse(broken.wordSynced)
        XCTAssertEqual(broken.synced, "[00:01.00]x")
    }

    /// То же название важнее пословности, при равном — пословный (как ПК `pick`).
    func testPickOrder() {
        let lines = Lrclib.Record(trackName: "gates", duration: 120, synced: "[00:01.00]lines", plain: nil)
        let word = Lrclib.Record(trackName: "gates", duration: 120, synced: "[00:01.00]<00:01.00>w", plain: nil, wordSynced: true)
        let otherWord = Lrclib.Record(trackName: "gates live", duration: 120, synced: "[00:01.00]<00:01.00>o", plain: nil, wordSynced: true)
        XCTAssertEqual(Lrclib.pick([lines, word], duration: 120, title: "gates").synced, word.synced)
        XCTAssertEqual(Lrclib.pick([otherWord, lines], duration: 120, title: "gates").synced, lines.synced)
    }
}
