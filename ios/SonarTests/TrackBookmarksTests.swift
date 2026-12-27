import Foundation
import XCTest
@testable import Sonar

@MainActor
final class TrackBookmarksTests: XCTestCase {
    private let a = TrackBookmarks.Recording(ref: "sc:1", duration: 121000)
    private let b = TrackBookmarks.Recording(ref: "ym:1", duration: 119000)
    private let work = TrackBookmarks.Work(title: "  Море   １", artist: "СЕВЕР")

    func testExactVersionAndBindingRequireConsent() throws {
        let folder = tempDirectory()
        defer { try? FileManager.default.removeItem(at: folder) }
        let book = TrackBookmarks(directory: folder)
        XCTAssertTrue(book.add(a, work: work, at: 63000, label: "\nПрипев   "))
        let first = try XCTUnwrap(book.rows.first)
        XCTAssertEqual(first.label, "Припев")
        XCTAssertEqual(first.action(a, work: nil), .seek)
        XCTAssertEqual(first.action(.init(ref: a.ref, duration: 120999), work: nil), .ask)
        XCTAssertEqual(first.action(.init(ref: b.ref, duration: a.duration), work: work), .ask)
        XCTAssertEqual(first.action(b, work: .init(title: "море 1", artist: "север")), .ask)
        XCTAssertEqual(first.action(b, work: nil), .hidden)
        XCTAssertEqual(first.action(b, work: .init(title: "море 2", artist: "север")), .hidden)
        let short = TrackBookmarks.Recording(ref: b.ref, duration: 63000)
        XCTAssertEqual(first.action(short, work: work), .outside)
        XCTAssertFalse(book.bind(first, to: short, work: work))
        XCTAssertFalse(book.bind(first, to: b, work: nil))
        XCTAssertTrue(book.bind(first, to: b, work: work))
        let restart = TrackBookmarks(directory: folder)
        let bound = try XCTUnwrap(restart.rows.first)
        XCTAssertEqual(bound.action(a, work: nil), .seek)
        XCTAssertEqual(bound.action(b, work: nil), .seek)
        XCTAssertEqual(bound.action(.init(ref: b.ref, duration: b.duration + 1), work: nil), .ask)
        XCTAssertFalse(book.remove(first))
        XCTAssertTrue(restart.remove(bound))
        XCTAssertFalse(book.current(bound))
        XCTAssertTrue(TrackBookmarks(directory: folder).rows.isEmpty)
    }

    func testNoStaleWritesBetweenOwnersOrAfterCorruption() throws {
        let root = tempDirectory()
        defer { try? FileManager.default.removeItem(at: root) }
        let folder = root.appendingPathComponent("a")
        let book = TrackBookmarks(directory: folder)
        let stale = TrackBookmarks(directory: folder)
        XCTAssertTrue(book.add(a, work: work, at: 0, label: ""))
        XCTAssertFalse(stale.add(a, work: work, at: 1, label: ""))
        XCTAssertTrue(TrackBookmarks(directory: root.appendingPathComponent("b")).rows.isEmpty)
        let file = folder.appendingPathComponent("track-bookmarks.v1.json")
        let bytes = Data("[".utf8)
        try bytes.write(to: file, options: .atomic)
        let invalid = TrackBookmarks(directory: folder)
        XCTAssertFalse(invalid.ready)
        XCTAssertFalse(invalid.add(b, work: work, at: 3, label: ""))
        XCTAssertFalse(book.remove(try XCTUnwrap(book.rows.first)))
        XCTAssertEqual(try Data(contentsOf: file), bytes)
    }

    func testBoundsReferencesAndControlCharacters() {
        let root = tempDirectory()
        defer { try? FileManager.default.removeItem(at: root) }
        let book = TrackBookmarks(directory: root)
        XCTAssertFalse(book.add(a, work: work, at: -1, label: ""))
        XCTAssertFalse(book.add(a, work: work, at: a.duration, label: ""))
        for ref in ["https://example.invalid", "local:/Music/private.mp3", "sc:", "ym:a?token=test"] {
            XCTAssertFalse(book.add(.init(ref: ref, duration: 10), work: work, at: 4, label: ""))
        }
        XCTAssertTrue(book.add(.init(ref: "local:abcdef-01", duration: 10), work: work, at: 4, label: "один\n\tдва"))
        XCTAssertEqual(book.rows.first?.label, "один два")
        XCTAssertTrue(book.add(a, work: work, at: 1, label: String(repeating: "𝄞", count: 120)))
        XCTAssertEqual(book.rows.first?.label.unicodeScalars.count, 80)
    }
}
