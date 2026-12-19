import XCTest
@testable import Sonar

final class PlayerSoundPanelTests: XCTestCase {
    func testOpeningFromQuickSoundAlwaysStartsOnEqualizer() {
        var panel = PlayerSoundPanelState()
        XCTAssertFalse(panel.isPresented)

        panel.open()
        XCTAssertTrue(panel.isPresented)
        XCTAssertEqual(panel.selection, .equalizer)
        panel.selection = .blend
        XCTAssertTrue(panel.isPresented, "смена раздела не закрывает шторку")

        panel.isPresented = false // кнопка системы или свайп вниз
        panel.open()
        XCTAssertEqual(panel.selection, .equalizer, "даже если в прошлый раз закрыли на сведении")
    }

    func testLeftAndRightSectionsHaveNativeLabelsForEveryLanguage() {
        XCTAssertEqual(PlayerSoundSection.allCases, [.equalizer, .blend])
        let labels = PlayerSoundSection.allCases.map(\.title)
        XCTAssertEqual(labels, ["Эквалайзер", "Сведение"])
        for lang in Lang.allCases where lang != .ru {
            for key in ["Звук"] + labels {
                XCTAssertEqual(I18n.lookup(key, lang: lang)?.lang, lang, "\(key): \(lang)")
            }
        }
    }
}
