import SwiftUI
import UIKit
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

    /// Рамка строки (`LyricPeekLine`) берёт число рядов и высоту только из этих функций: при любом исходе поиска —
    /// загрузка, синхронный текст, текст без времени, не найден, ошибка — они одинаковы, раскладка не прыгает.
    func testReservedFrameIsSameInEveryPhase() {
        XCTAssertEqual(Set(LyricPeek.Phase.allCases), [.loading, .none, .error, .unsynced, .synced], "новая фаза — проверить резерв")
        for scaled: CGFloat in [44, 56, 88] {
            let heights = LyricPeek.Phase.allCases.map { LyricPeek.reservedHeight(for: $0, scaledMinHeight: scaled) }
            XCTAssertEqual(Set(heights), [scaled], "высота резерва не зависит от фазы и растёт с Dynamic Type")
        }
        let lines = LyricPeek.Phase.allCases.map { LyricPeek.reservedLines(for: $0) }
        XCTAssertEqual(Set(lines), [2], "два ряда во всех фазах")
    }

    /// Фаза, которую считает `resolve`, при любом исходе поиска даёт один и тот же резерв.
    func testReservedFrameForEveryResolvedOutcome() {
        let outcomes: [LyricPeek] = [
            resolve(store: nil), // ещё не искали
            resolve(loading: true),
            resolve(failed: .notFound),
            resolve(failed: .other),
            resolve(lyrics: lyrics(synced: false)),
            resolve(lyrics: lyrics(), time: 7),
            resolve(lyrics: lyrics(), time: 500), // песня закончилась
        ]
        let heights = outcomes.map { LyricPeek.reservedHeight(for: $0.phase, scaledMinHeight: 44) }
        XCTAssertEqual(Set(heights), [44])
        XCTAssertEqual(Set(outcomes.map { LyricPeek.reservedLines(for: $0.phase) }), [2])
    }

    /// Native SwiftUI layout, not just the constant returned by the reservation helper.
    @MainActor
    func testHostedLineFitsSameReserveWithAndWithoutUnusualGlyphs() {
        let lyrics = "🧑🏽‍🚀 دعا ꧁ ቃል 文字 ⚡️ " + String(repeating: "Звучит 🎶 сейчас ", count: 6)
        for size in [DynamicTypeSize.large, .accessibility3, .accessibility5] {
            for width: CGFloat in [280, 335] {
                func height(_ phase: LyricPeek.Phase, _ line: String = "") -> CGFloat {
                    let peek = LyricPeek(ref: "sc:1", phase: phase, line: line)
                    let host = UIHostingController(rootView: LyricPeekLine(peek: peek, onTap: {})
                        .dynamicTypeSize(size))
                    return host.sizeThatFits(in: CGSize(width: width, height: 600)).height
                }
                let empty = height(.loading)
                XCTAssertGreaterThan(empty, 0)
                for phase in [LyricPeek.Phase.none, .error, .unsynced] {
                    XCTAssertEqual(height(phase), empty, accuracy: 0.5)
                }
                XCTAssertEqual(height(.synced, lyrics), empty, accuracy: 0.5)
            }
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
        XCTAssertEqual(end.line, "", "после последней строки — пусто, но место на месте")
    }

    func testTimeOffsetShiftsLine() {
        // сдвиг синхронизации уже в `time` (position + offset): та же позиция, другая строка
        XCTAssertEqual(resolve(lyrics: lyrics(), time: 6 + 10).line, "Вторая")
        XCTAssertEqual(resolve(lyrics: lyrics(), time: 6).line, "Первая")
    }
}
