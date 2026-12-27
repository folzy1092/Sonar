import XCTest
import SwiftUI
@testable import Sonar

@MainActor
final class ListeningDetailsTests: XCTestCase {
    private func fixture(monthBoundary: Bool = false) throws -> (PlayLog, ListeningDetails, URL) {
        let dir = tempDirectory()
        let log = PlayLog(file: dir.appendingPathComponent("plays.json"))
        let t = try XCTUnwrap(ISO8601DateFormatter().date(from: "2026-10-25T00:30:00Z"))
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = try XCTUnwrap(TimeZone(identifier: "Europe/Berlin"))
        var a = makeTrack("local:sensitive", "А и Б", title: "Тест «曲»")
        a.artists = [" А ", "Б", "б", ""].map { ArtistRef(ref: "", name: $0, avatarURL: nil) }
        a.url = "file:///private/do-not-export"
        log.started(a, at: t, listenedMs: 21_000)
        log.started(a, at: t + 3600.001, listenedMs: 30_123)
        var now = t + 4000
        if monthBoundary {
            var b = makeTrack("sc:2", "A,B & C")
            log.started(b, at: t + 1, listenedMs: 10_000)
            b.ref = "sc:3"
            b.artists = ["А", "В"].map { ArtistRef(ref: "", name: $0, avatarURL: nil) }
            log.started(b, at: t + 3700, listenedMs: 10_000)
            log.started(makeTrack("sc:missing", ""), at: t + 3750, listenedMs: 2_000)
            now += 8 * 86_400
        }
        let report = ListeningCalendar.report(log.rows, selected: now, days: monthBoundary ? 30 : 7, calendar: calendar, now: now)
        let period = try XCTUnwrap(ListeningDetails(report: report, rows: log.rows, tracks: log.tracks, calendar: calendar, now: now))
        return (log, period, dir)
    }

    func testDifferentOffsetSameWallTimeAndAllowListRoundTrip() throws {
        let (_, period, dir) = try fixture()
        defer { try? FileManager.default.removeItem(at: dir) }
        let file = dir.appendingPathComponent("example.json")
        for lang in Lang.allCases {
            for names in [true, false] {
                for times in [true, false] {
                    let export = ListeningExport(period, options: .init(language: lang, names: names, times: times))
                    XCTAssertEqual(export.schema, "sonar.listening.v1")
                    XCTAssertEqual(export.language, lang.rawValue)
                    XCTAssertEqual(export.timeZone, "Europe/Berlin")
                    XCTAssertEqual(export.from, "2026-10-19")
                    XCTAssertEqual(export.through, "2026-10-25")
                    XCTAssertEqual(export.rows.map(\.day), ["2026-10-25", "2026-10-25"])
                    XCTAssertEqual(export.rows.map(\.listened_ms), [21_000, 30_123])
                    XCTAssertEqual(export.rows.compactMap(\.started_at),
                                   times ? ["2026-10-25T00:30:00.000Z", "2026-10-25T01:30:00.001Z"] : [])
                    let data = try export.encoded()
                    let keys = Set(["day", "listened_ms"] + (names ? ["title", "artist"] : []) + (times ? ["started_at"] : []))
                    let json = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
                    let rows = try XCTUnwrap(json["rows"] as? [[String: Any]])
                    XCTAssertEqual(Set(export.columns.keys), keys)
                    for row in rows { XCTAssertEqual(Set(row.keys), keys) }
                    let text = String(decoding: data, as: UTF8.self)
                    XCTAssertFalse(text.contains("sensitive") || text.contains("private"))
                    XCTAssertEqual(text.contains("Тест «曲»"), names)
                    if lang != .ru {
                        for key in ["Календарь", "Длительность", "Название трека", "Артист", "Точное время начала"] {
                            XCTAssertNotNil(I18n.dictionaries[lang]?[key], "\(lang) \(key)")
                        }
                    }
                    try data.write(to: file, options: .atomic)
                    try export.verify(at: file, expected: data)
                    if lang == .ru, names, times {
                        let sample = XCTAttachment(data: try Data(contentsOf: file), uniformTypeIdentifier: "public.json")
                        sample.name = "ios-s08.json"
                        sample.lifetime = .keepAlways
                        add(sample)
                    }
                    try Data("{}".utf8).write(to: file, options: .atomic)
                    XCTAssertThrowsError(try export.verify(at: file, expected: data))
                }
            }
        }
    }

    func testCreditsAndDeduplicatedRetrospectiveAcrossMonth() throws {
        let (_, period, dir) = try fixture(monthBoundary: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        XCTAssertEqual(period.artists.count, 3)
        let focus = try XCTUnwrap(period.artists.first)
        XCTAssertEqual(focus.name, "А")
        XCTAssertEqual(focus.tracks.count, 2)
        let links = period.links(focus)
        XCTAssertEqual(Set(links.map(\.id)), ["б", "в"])
        XCTAssertEqual(links.first { $0.id == "б" }?.tracks.map(\.row.ref), ["local:sensitive"])
        XCTAssertEqual(period.top?.count, 2)
        XCTAssertEqual(period.top?.entry.title, "Тест «曲»")
        XCTAssertEqual(period.total, 63_123)
        XCTAssertEqual(period.busiest?.ms, 63_123)
        XCTAssertEqual(period.diversity, 80)
    }

    func testDetailsNarrowLayoutAndLanguage() async throws {
        let (log, period, dir) = try fixture(monthBoundary: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let settings = SettingsStore.shared
        let before = settings.value(Lang.settingKey)
        defer { settings.set(Lang.settingKey, before ?? .string(""), fromSync: true) }
        for lang in [Lang.ru, .de] {
            settings.set(Lang.settingKey, .string(lang.rawValue), fromSync: true)
            for target in [ListeningDestination.artists, .recap, .export, .edit(1)] {
                let view = ListeningDetailsSheet(target: target, log: log, read: log.read, period: period)
                    .environment(ChromeState())
                    .environment(Router())
                    .environment(SettingsStore.shared)
                    .environment(PlaybackEngine.shared)
                    .environment(OfflineMode.shared)
                    .environment(LibraryStore.shared)
                    .environment(\.locale, lang.locale)
                    .environment(\.dynamicTypeSize, lang == .de ? .accessibility1 : .large)
                    .environment(\.colorScheme, .dark)
                let host = UIHostingController(rootView: view)
                host.safeAreaRegions = []
                let window = UIWindow(frame: CGRect(x: 0, y: 0, width: 320, height: 844))
                window.rootViewController = host
                window.isHidden = false
                defer { window.isHidden = true }
                window.layoutIfNeeded()
                try await Task.sleep(for: .milliseconds(100))
                host.view.layoutIfNeeded()
                let format = UIGraphicsImageRendererFormat()
                format.scale = 1
                let image = UIGraphicsImageRenderer(bounds: host.view.bounds, format: format).image { _ in
                    host.view.drawHierarchy(in: host.view.bounds, afterScreenUpdates: true)
                }
                XCTAssertEqual(image.size.width, 320, accuracy: 1)
                let sample = XCTAttachment(image: image)
                sample.name = "history-\(lang.rawValue)-\(target)"
                sample.lifetime = .keepAlways
                add(sample)
            }
        }
    }
}
