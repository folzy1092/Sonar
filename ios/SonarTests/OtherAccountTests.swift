import XCTest
@testable import Sonar

final class OtherAccountTests: XCTestCase {
    /// Кнопка «Другой аккаунт» в «Сервисах» переведена на все языки, без длинного тире.
    func testScreenStringsTranslated() {
        for lang in Lang.allCases where lang != .ru {
            let value = I18n.dictionaries[lang]?["Другой аккаунт"]
            XCTAssertNotNil(value, "\(lang)")
            XCTAssertFalse(value?.contains("—") ?? false, "\(lang)")
        }
    }
}
