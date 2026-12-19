import SwiftUI
import UIKit
import XCTest
@testable import Sonar

/// Пустая строка не занимает место; виден только синхронный текст текущего трека.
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

    @MainActor
    func testHostedLineOnlyTakesSpaceForNonemptySyncedText() {
        for size in [DynamicTypeSize.large, .accessibility3, .accessibility5] {
            func height(_ peek: LyricPeek) -> CGFloat {
                let host = UIHostingController(rootView: LyricPeekLine(peek: peek, onTap: {})
                    .dynamicTypeSize(size))
                return host.sizeThatFits(in: CGSize(width: 280, height: 600)).height
            }

            let hidden = [
                resolve(store: nil),
                resolve(failed: .notFound),
                resolve(failed: .other),
                resolve(lyrics: lyrics(synced: false)),
                resolve(lyrics: lyrics(), time: 500),
                resolve(current: "sc:2", store: "sc:1", lyrics: lyrics(), time: 7),
                LyricPeek(ref: "sc:1", phase: .synced, line: " \n "),
            ]
            for peek in hidden {
                XCTAssertFalse(peek.isVisible)
                XCTAssertEqual(height(peek), 0, accuracy: 0.5)
            }
            let valid = resolve(lyrics: lyrics(), time: 7)
            let long = LyricPeek(ref: "sc:1", phase: .synced, line: String(repeating: "Звучит сейчас ", count: 10))
            XCTAssertGreaterThan(height(valid), 0)
            XCTAssertEqual(height(long), height(valid), accuracy: 0.5)
        }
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
        // и ошибка прошлого трека новому не приписывается
        XCTAssertEqual(resolve(current: "sc:2", store: "sc:1", failed: .notFound).phase, .loading)
    }

    func testSyncedEmptyAtSongEnd() {
        let end = resolve(lyrics: lyrics(), time: 500)
        XCTAssertEqual(end.phase, .synced)
        XCTAssertEqual(end.line, "", "после последней строки — пусто")
    }

    func testTimeOffsetShiftsLine() {
        // сдвиг синхронизации уже в `time` (position + offset): та же позиция, другая строка
        XCTAssertEqual(resolve(lyrics: lyrics(), time: 6 + 10).line, "Вторая")
        XCTAssertEqual(resolve(lyrics: lyrics(), time: 6).line, "Первая")
    }
}
