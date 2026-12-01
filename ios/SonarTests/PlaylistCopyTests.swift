import XCTest
@testable import Sonar

// «В мои плейлисты» и «Сохранить очередь» (COMMUNITY Э10) — порт `windows/src/lib/playlist-copy.test.ts`. Общий пример —
// `windows/src/lib/playlist-copy.fixture.json`: имя копии, свободное имя и что брать из очереди сходятся с ПК.
final class PlaylistCopyTests: XCTestCase {
    private struct Fixture: Decodable {
        struct Copy: Decodable { var name: String; var taken: [String]; var max: Int?; var out: String }
        struct Free: Decodable { var name: String; var taken: [String]; var out: String }
        struct Queue: Decodable { var refs: [String]; var order: [Int]; var max: Int; var out: [String] }
        var copyName: [Copy]
        var freeName: [Free]
        var queueTracks: [Queue]
    }

    private func fixture() throws -> Fixture {
        let url = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("windows/src/lib/playlist-copy.fixture.json")
        try XCTSkipUnless(FileManager.default.fileExists(atPath: url.path), "нет общего примера рядом с тестами")
        return try JSONDecoder().decode(Fixture.self, from: Data(contentsOf: url))
    }

    func testCopyNameMatchesPC() throws {
        for c in try fixture().copyName {
            XCTAssertEqual(PlaylistCopy.copyName(c.name, taken: c.taken, max: c.max ?? 200), c.out, c.name)
        }
    }

    func testFreeNameMatchesPC() throws {
        for c in try fixture().freeName {
            XCTAssertEqual(PlaylistCopy.freeName(c.name, taken: c.taken, max: 200), c.out)
        }
    }

    func testQueueTracksMatchPC() throws {
        for c in try fixture().queueTracks {
            XCTAssertEqual(PlaylistCopy.queueTracks(c.refs, order: c.order, ref: { $0 }, max: c.max), c.out)
        }
    }

    func testOriginAndName() {
        XCTAssertEqual(PlaylistCopy.origin(context: "wave", title: "Sonar Mix по «X»"), .wave)
        XCTAssertEqual(PlaylistCopy.origin(context: "mix:similar", title: "Похоже на «Зомби»"), .mix("Похоже на «Зомби»"))
        XCTAssertEqual(PlaylistCopy.origin(context: "mix:x", title: "  "), .queue)
        XCTAssertEqual(PlaylistCopy.origin(context: nil, title: nil), .queue)
        let date = DateComponents(calendar: Calendar(identifier: .gregorian), year: 2026, month: 12, day: 1, hour: 12).date!
        XCTAssertEqual(PlaylistCopy.queueName("Sonar Mix", date: date, locale: Locale(identifier: "ru")), "Sonar Mix · 1 дек")
        XCTAssertEqual(PlaylistCopy.queueName("Queue", date: date, locale: Locale(identifier: "en")), "Queue · Dec 1")
    }
}
