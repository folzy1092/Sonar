import XCTest
@testable import Sonar

/// Подсказки первого запуска (`OnboardingTips.swift`): геометрия выреза и тексты. Слой на экране — на живом приложении.
final class OnboardingTipsTests: XCTestCase {
    private let screen = CGRect(x: 0, y: 0, width: 390, height: 844)

    func testElementInsideScreenIsVisible() {
        XCTAssertTrue(TipLayout.isVisible(CGRect(x: 20, y: 100, width: 200, height: 80), in: screen))
        XCTAssertTrue(TipLayout.isVisible(CGRect(x: 0, y: 792, width: 390, height: 52), in: screen), "вплотную к краю")
    }

    func testElementOutsideOrCutByScreenEdgeIsNotVisible() {
        XCTAssertFalse(TipLayout.isVisible(CGRect(x: 20, y: 800, width: 100, height: 52), in: screen), "торчит снизу")
        XCTAssertFalse(TipLayout.isVisible(CGRect(x: -80, y: 100, width: 100, height: 52), in: screen), "ушёл влево")
        XCTAssertFalse(TipLayout.isVisible(CGRect(x: 20, y: 900, width: 100, height: 52), in: screen), "за экраном")
        XCTAssertFalse(TipLayout.isVisible(.zero, in: screen), "пустая рамка")
        XCTAssertFalse(TipLayout.isVisible(CGRect(x: 20, y: 100, width: 0, height: 50), in: screen))
    }

    func testHoleIsWiderThanElementAndStaysOnScreen() {
        let hole = TipLayout.hole(for: CGRect(x: 100, y: 100, width: 80, height: 50), in: screen)
        XCTAssertEqual(hole, CGRect(x: 92, y: 92, width: 96, height: 66))
        let edge = TipLayout.hole(for: CGRect(x: 0, y: 792, width: 390, height: 52), in: screen)
        XCTAssertEqual(edge, CGRect(x: 0, y: 784, width: 390, height: 60), "у края вырез обрезается экраном")
    }

    func testCardGoesAboveBottomElementsAndBelowTopOnes() {
        XCTAssertTrue(TipLayout.cardAbove(CGRect(x: 0, y: 740, width: 90, height: 60), in: screen), "таб-бар внизу")
        XCTAssertFalse(TipLayout.cardAbove(CGRect(x: 20, y: 120, width: 200, height: 90), in: screen), "Sonar Mix вверху")
    }

    func testRadiusIsCapsuleForNarrowAndCappedForWide() {
        XCTAssertEqual(TipLayout.radius(CGRect(x: 0, y: 0, width: 80, height: 30)), 15)
        XCTAssertEqual(TipLayout.radius(CGRect(x: 0, y: 0, width: 300, height: 120)), TipLayout.maxRadius)
    }

    func testEveryTipHasTitleAndText() {
        for id in OnboardingCore.tipIDs {
            XCTAssertFalse(OnboardingTipText.title(id).isEmpty, id)
            XCTAssertFalse(OnboardingTipText.text(id).isEmpty, id)
        }
        XCTAssertEqual(OnboardingTipText.title("нет такой"), "")
    }

    /// Все строки слоя подсказок и «О приложении» переведены на en, uk, es, de, pl (русский — сам ключ).
    func testTipStringsAreTranslatedEverywhere() {
        var keys = ["Пропустить", "{n} из {total}", "Дальше", "Готово", "Показать", "Не надо", "Показать, что где?",
                    "Показать подсказки снова", "Коротко покажу, что где в приложении",
                    "В офлайн-режиме подсказки не показываются", "Подсказки покажутся после входа"]
        for id in OnboardingCore.tipIDs { keys += [OnboardingTipText.title(id), OnboardingTipText.text(id)] }
        for lang in [Lang.en, .uk, .es, .de, .pl] {
            let dict = I18n.dictionaries[lang] ?? [:]
            for key in keys {
                XCTAssertNotNil(dict[key], "\(lang): нет перевода «\(key)»")
            }
        }
    }
}
