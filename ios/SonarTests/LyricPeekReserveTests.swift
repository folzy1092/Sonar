import XCTest
@testable import Sonar

/// Строка текста под названием в плеере (`LyricPeek`): место занято при любом исходе поиска, текст — только
/// синхронный и только для трека, который играет сейчас.
final class LyricPeekReserveTests: XCTestCase {
    private func lyrics(synced: Bool = true, _ texts: [String] = ["Первая", "Вторая", "Третья"]) -> Lyrics {
        Lyrics(lines: texts.enumerated().map { i, text in
            LyricLine(id: 0, start: Double(i) * 10 + 5, end: Double(i) * 10 + 14, text: text, words: [])
        }, synced: synced, source: Lyrics.lrclib)
    }

    private func resolve(current: String = "sc:1", store: String? = "sc:1", loading: Bool = false,
                         failed: LyricPeek.Failure? = nil, lyrics: Lyrics? = nil, time: Double = 0) -> LyricPeek {
        LyricPeek.resolve(currentRef: current, storeRef: store, loading: loading, failed: failed, lyrics: lyrics, time: time)
    }

    func testPlaceIsReservedInEveryOutcome() {
        let outcomes: [LyricPeek] = [
            resolve(store: nil), // ещё не искали
            resolve(loading: true),
            resolve(failed: .notFound),
            resolve(failed: .other),
            resolve(lyrics: lyrics(synced: false)),
            resolve(lyrics: lyrics(), time: 7),
            resolve(lyrics: lyrics(), time: 500), // песня закончилась
        ]
        XCTAssertTrue(outcomes.allSatisfy(\.reserved), "место под строку держится всегда — раскладка не прыгает")
    }

    func testPhases() {
        XCTAssertEqual(resolve(store: nil).phase, .loading)
        XCTAssertEqual(resolve(loading: true).phase, .loading)
        XCTAssertEqual(resolve(failed: .notFound).phase, .none)
        XCTAssertEqual(resolve(failed: .other).phase, .error)
        XCTAssertEqual(resolve(lyrics: lyrics(synced: false)).phase, .unsynced)
        XCTAssertEqual(resolve(lyrics: lyrics(), time: 7).phase, .synced)
        XCTAssertEqual(resolve().phase, .loading, "ни текста, ни ошибки, ни загрузки — ещё не начали")
    }

    func testTextOnlyForSyncedOfCurrentTrack() {
        XCTAssertEqual(resolve(lyrics: lyrics(), time: 7).line, "Первая")
        XCTAssertEqual(resolve(lyrics: lyrics(), time: 17).line, "Вторая")
        for peek in [resolve(store: nil), resolve(loading: true), resolve(failed: .notFound), resolve(failed: .other),
                     resolve(lyrics: lyrics(synced: false), time: 7)] {
            XCTAssertEqual(peek.line, "", "\(peek.phase): без синхронного текста строка пустая")
            XCTAssertFalse(peek.isVisible)
        }
    }

    func testLateAnswerForOldTrackIsIgnored() {
        // трек сменился на sc:2, а хранилище ещё держит текст sc:1 (или ответ для него только что пришёл)
        let late = resolve(current: "sc:2", store: "sc:1", lyrics: lyrics(), time: 7)
        XCTAssertEqual(late.phase, .loading)
        XCTAssertEqual(late.line, "", "строка прошлой песни не показывается")
        XCTAssertEqual(late.ref, "sc:2")
        XCTAssertTrue(late.reserved)
        // и ошибка прошлого трека новому не приписывается
        XCTAssertEqual(resolve(current: "sc:2", store: "sc:1", failed: .notFound).phase, .loading)
    }

    func testSyncedEmptyAtSongEnd() {
        let end = resolve(lyrics: lyrics(), time: 500)
        XCTAssertEqual(end.phase, .synced)
        XCTAssertEqual(end.line, "", "после последней строки — пусто, но место на месте")
        XCTAssertTrue(end.reserved)
    }

    func testTimeOffsetShiftsLine() {
        // сдвиг синхронизации уже в `time` (position + offset): та же позиция, другая строка
        XCTAssertEqual(resolve(lyrics: lyrics(), time: 6 + 10).line, "Вторая")
        XCTAssertEqual(resolve(lyrics: lyrics(), time: 6).line, "Первая")
    }
}
