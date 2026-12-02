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

    func testStringsTranslated() {
        let keys = ["Набор в дорогу", "Скачать заранее музыку на поездку: половина — Sonar Mix, половина — Любимые",
                    "{n} ч", "Качаю {n} — примерно {h} ч музыки", "Всё подходящее уже скачано",
                    "Не из чего собрать: Sonar Mix не ответил, а Любимых нет"]
        for lang in Lang.allCases where lang != .ru {
            let dict = I18n.dictionaries[lang] ?? [:]
            for key in keys { XCTAssertNotNil(dict[key], "\(lang): \(key)") }
        }
    }
}
