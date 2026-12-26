import XCTest
@testable import Sonar

/// «Набор в дорогу» — те же случаи, что ПК `windows/src/lib/travel-set.test.ts`.
final class TravelSetTests: XCTestCase {
    private func track(_ ref: String, minutes: Int = 30, available: Bool = true) -> Track {
        Track(ref: ref, title: ref, artist: "a", artists: [], album: nil, durationMs: minutes * 60_000,
              coverURL: nil, url: nil, explicit: false, available: available, plays: nil, tags: nil)
    }

    func testAlternatesUntilHoursFilled() {
        let wave = ["w1", "w2", "w3"].map { track($0) }
        let liked = ["l1", "l2"].map { track($0) }
        let list = TravelSet.pick(wave: wave, liked: liked, hours: 1.5, have: [])
        XCTAssertEqual(list.map(\.ref), ["w1", "l1", "w2"])
        XCTAssertEqual(TravelSet.hoursOf(list), 1.5)
        XCTAssertEqual(TravelSet.hoursText(1.5), "1.5")
        XCTAssertEqual(TravelSet.hoursText(2), "2")
    }

    func testSkipsUnavailableDownloadedAndRepeats() {
        let wave = [track("w1"), track("x", available: false)]
        let liked = ["w1", "l1", "l2", "l3"].map { track($0) }
        let list = TravelSet.pick(wave: wave, liked: liked, hours: 2, have: ["l1"])
        XCTAssertEqual(list.map(\.ref), ["w1", "l2", "l3"])
    }

    func testUnknownLengthCountsAsAverageTrack() {
        let list = [track("a", minutes: 0)]
        XCTAssertEqual(TravelSet.hoursOf(list), 0.1)
        XCTAssertEqual(TravelSet.waveWanted(8), 80)
        XCTAssertEqual(TravelSet.waveWanted(20), 120)
    }

    func testTravelOnlyMeasuresSelectedNewAudioAndItsMissingFiles() throws {
        let dir = tempDirectory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let coverDir = dir.appendingPathComponent("covers", isDirectory: true)
        try FileManager.default.createDirectory(at: coverDir, withIntermediateDirectories: true)
        var a = track("ym:a", minutes: 1), b = track("sc:b", minutes: 1), c = track("yt:c", minutes: 0)
        a.coverURL = "https://cdn.invalid/a-large.jpg"
        b.coverURL = "https://cdn.invalid/a-t500x500.jpg?w=1"
        let savedCover = "https://cdn.invalid/c.jpg"
        c.coverURL = savedCover
        let cover = coverDir.appendingPathComponent(DownloadStore.coverName(savedCover))
        try Data([1]).write(to: cover)
        let saved = track("ym:saved")
        try Data([1]).write(to: dir.appendingPathComponent("saved.mp3"))
        let files = DownloadStore.FileSnapshot(directory: dir, entries: [
            saved.ref: .init(track: saved, file: "saved.mp3", quality: "MP3", bytes: 1)
        ], queued: ["yt:queued"])
        func list(_ id: String, _ tracks: [Track]) -> SonarPlaylist {
            SonarPlaylist(id: id, name: id, tracks: tracks, hidden: false, createdAt: 0, updatedAt: 0)
        }
        let lists = [
            list("ignored", [track("sc:other")]),
            list("one", [a, b, saved, track("yt:queued"), track("sp:x"), track("local:file"), track("vk:x")]),
            list("two", [b, track("yt:c", available: false), c, a])
        ]
        let source = TravelPlan.Source.select(lists, ids: ["one", "two"])
        var checked: [String] = []
        let plan = try TravelPlan.estimate(source: source, files: files, quality: "high") { ref in
            checked.append(ref)
            return ref == a.ref
        }
        XCTAssertEqual(checked, [a.ref, b.ref, c.ref])
        XCTAssertEqual(plan.batch.tracks, [a, b, c])
        XCTAssertEqual(plan.batch.bytes, 7_800_000)
        XCTAssertEqual(plan.missingCovers, 1)
        XCTAssertEqual(plan.missingLyrics, 2)
        XCTAssertEqual(plan.confirmed(source: source, quality: "high", files: files), [a, b, c])
        XCTAssertNil(plan.confirmed(source: source, quality: "lossless", files: files))
        XCTAssertNil(plan.confirmed(source: .select(lists, ids: ["two"]), quality: "high", files: files))

        // Между расчётом и подтверждением один файл пропал, другой трек уже поставили в очередь.
        try Data().write(to: cover)
        try FileManager.default.removeItem(at: dir.appendingPathComponent("saved.mp3"))
        let changed = DownloadStore.FileSnapshot(directory: dir, entries: files.entries, queued: ["yt:queued", a.ref])
        XCTAssertEqual(plan.confirmed(source: source, quality: "high", files: changed), [b, c])
        let next = try TravelPlan.estimate(source: source, files: changed, quality: "high") { _ in false }
        XCTAssertEqual(next.batch.tracks, [b, saved, c])
        XCTAssertEqual(next.missingCovers, 2)
    }

    func testEmptySelectionDoesNotInspectLyricsOrInsertMix() throws {
        let dir = tempDirectory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let files = DownloadStore.FileSnapshot(directory: dir, entries: [:], queued: [])
        let list = SonarPlaylist(id: "x", name: "", tracks: [track("ym:x")], hidden: false, createdAt: 0, updatedAt: 0)
        let plan = try TravelPlan.estimate(source: .select([list], ids: []), files: files, quality: "medium") { _ in
            XCTFail("Ничего не выбрано")
            return false
        }
        XCTAssertEqual(plan.batch.bytes, 0)
        XCTAssertTrue(plan.batch.tracks.isEmpty)
        XCTAssertNil(plan.confirmed(source: .mix(list.tracks), quality: "medium", files: files))
    }

    func testStringsTranslated() {
        let keys = ["Набор в дорогу", "Скачать заранее музыку на поездку: половина из Sonar Mix, половина из Любимых",
                    "{n} ч", "Качаю {n}, примерно {h} ч музыки", "Всё подходящее уже скачано",
                    "Собрать нечего: Sonar Mix не ответил, Любимых нет"]
        for lang in Lang.allCases where lang != .ru {
            let dict = I18n.dictionaries[lang] ?? [:]
            for key in keys { XCTAssertNotNil(dict[key], "\(lang): \(key)") }
        }
    }
}
