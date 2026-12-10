import XCTest
@testable import Sonar

/// Ширина капсулы «Слушать» и выбор ряда действий плейлиста (`ListenCapsuleMetrics`): подпись самого длинного
/// перевода влезает в одну строку, на iPhone 375 pt у своего плейлиста вторичные кнопки уходят во второй ряд.
final class ListenCapsuleMetricsTests: XCTestCase {
    /// iPhone 375 pt (самый узкий под iOS 18) минус поля экрана 2 × 16.
    private let narrowest: CGFloat = 375 - 32

    /// «Слушать» / «Пауза» на всех языках iOS — из словарей `I18n`, не руками.
    private var dictionaryLabels: [(lang: Lang, text: String)] {
        Lang.allCases.flatMap { lang in
            ["Слушать", "Пауза"].map { (lang, I18n.translate($0, lang: lang)) }
        }
    }

    func testMinimumWidthCoversLabelsFromDictionaries() {
        let m = ListenCapsuleMetrics.self
        XCTAssertEqual(dictionaryLabels.count, Lang.allCases.count * 2)
        for (lang, text) in dictionaryLabels {
            XCTAssertFalse(text.isEmpty, "\(lang)")
            XCTAssertLessThanOrEqual(text.count, m.longestLabelLength, "\(lang): \(text)")
            let needed = m.iconSide + m.iconSpacing + m.estimatedTextWidth(text) + m.sidePadding * 2
            XCTAssertGreaterThanOrEqual(m.minimumWidth, needed, "\(lang): \(text)")
        }
    }

    func testDictionariesReallyTranslateLabels() {
        // защита теста выше: словари не должны молча отдавать русский ключ
        XCTAssertEqual(I18n.translate("Слушать", lang: .en), "Play")
        XCTAssertEqual(I18n.translate("Слушать", lang: .de), "Abspielen")
        XCTAssertNotEqual(I18n.translate("Пауза", lang: .pl), "Пауза")
    }

    func testMinimumWidthLeavesRoomOnNarrowestPhone() {
        // капсула + хотя бы две круглые кнопки не ломают раскладку «капсула + второй ряд»
        XCTAssertLessThan(ListenCapsuleMetrics.minimumWidth, narrowest)
    }

    func testOwnPlaylistGoesToTwoRowsOnNarrowPhones() {
        // свой плейлист: ⤮ ✎ ⊕ ⤴ — четыре круглые кнопки
        for width in [narrowest, 390 - 32] as [CGFloat] {
            XCTAssertFalse(ListenCapsuleMetrics.fitsInOneRow(available: width, circleCount: 4), "\(width)")
        }
    }

    func testRowChoiceByWidthAndCircleCount() {
        // ширина экрана - поля 2 × 16; капсула минимум 160 pt, каждая круглая кнопка 52 + 12
        let expected: [(screen: CGFloat, circles: Int, oneRow: Bool)] = [
            (375, 2, true), (375, 3, false), (375, 4, false),
            (390, 2, true), (390, 3, true), (390, 4, false),
            (430, 2, true), (430, 3, true), (430, 4, false),
        ]
        for e in expected {
            XCTAssertEqual(ListenCapsuleMetrics.fitsInOneRow(available: e.screen - 32, circleCount: e.circles), e.oneRow,
                           "\(e.screen) pt, кругов: \(e.circles)")
        }
    }

    func testFewCirclesStayInOneRowOnWidePhone() {
        XCTAssertTrue(ListenCapsuleMetrics.fitsInOneRow(available: 430 - 32, circleCount: 2))
        XCTAssertTrue(ListenCapsuleMetrics.fitsInOneRow(available: 430 - 32, circleCount: 3))
        XCTAssertFalse(ListenCapsuleMetrics.fitsInOneRow(available: 430 - 32, circleCount: 4))
    }
}
