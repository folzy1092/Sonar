import Foundation
import XCTest
@testable import Sonar

final class WidgetLocalizationTests: XCTestCase {
    private let languages = ["ru", "en", "uk", "es", "de", "pl"]

    private func checkTables(in root: URL) throws {
        let required = Set(PlayTarget.allCases.map(\.title) + [
            "Любимые, Sonar Mix и быстрый плейлист — в одно касание.",
            "Что включать", "Кнопка Sonar", "Sonar — кнопка",
            "Одно касание — и играет Sonar Mix, Любимые, быстрый плейлист или капсула дня.",
            "Знак Sonar на экране блокировки: касание — и играет Sonar Mix.",
            "Открывает Sonar и включает Sonar Mix.", "Открыть Sonar Mix",
        ])
        for language in languages {
            let url = root.appendingPathComponent("\(language).lproj/Localizable.strings")
            let data = try Data(contentsOf: url)
            let table = try XCTUnwrap(try PropertyListSerialization.propertyList(from: data, format: nil) as? [String: String], language)
            XCTAssertEqual(Set(table.keys), required, language)
            for (key, value) in table {
                XCTAssertFalse(value.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, "\(language): \(key)")
                if language == "ru" { XCTAssertEqual(value, key, key) }
                // Some Ukrainian words legitimately match Russian ("Капсула дня"); Latin-script
                // translations must not silently copy the Russian fallback (the product name is fine).
                if ["en", "es", "de", "pl"].contains(language) {
                    XCTAssertNil(value.range(of: #"[А-Яа-яЁё]"#, options: .regularExpression), "\(language): \(key)")
                }
            }
        }
    }

    func testWidgetSourceLocalizations() throws {
        let root = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("SonarWidget")
        try XCTSkipUnless(FileManager.default.fileExists(atPath: root.path), "нет исходников рядом с тестами")
        try checkTables(in: root)
    }

    #if os(iOS)
    func testAllTablesRegisteredInEmbeddedWidget() throws {
        let plugins = try XCTUnwrap(Bundle.main.builtInPlugInsURL)
        let root = plugins.appendingPathComponent("SonarWidget.appex")
        let widget = try XCTUnwrap(Bundle(url: root))
        XCTAssertTrue(Set(languages).isSubset(of: Set(widget.localizations)), "\(widget.localizations)")
        try checkTables(in: root)
    }
    #endif
}
