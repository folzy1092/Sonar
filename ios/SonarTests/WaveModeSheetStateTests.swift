import XCTest
@testable import Sonar

/// Шторка настроений Sonar Mix (`WaveModeSheet`): раскладка плиток (названия целиком, одна колонка при нехватке
/// места), применение выбора при закрытии и то, что подбор / язык / жанр / настроение переживают повторное открытие.
@MainActor
final class WaveModeSheetStateTests: XCTestCase {
    // MARK: раскладка

    func testTwoColumnsWhenWidestTitleFits() {
        // на «Концентрации» в 16 pt плитка вдвое уже, чем нужно, — одна колонка; хватает — две
        let widest: CGFloat = 100
        let need = WaveModeLayout.tileWidthNeeded(widestTitle: widest)
        let enough = need * 2 + WaveModeLayout.spacing
        XCTAssertEqual(WaveModeLayout.columns(available: enough, widestTitle: widest), 2)
        XCTAssertEqual(WaveModeLayout.columns(available: enough - 2, widestTitle: widest), 1, "на пиксель-другой меньше — уже не влезает")
        XCTAssertEqual(WaveModeLayout.columns(available: 0, widestTitle: widest), 1, "до измерения не обещаем, что две колонки поместятся")
    }

    func testRealTitlesOnPhoneWidths() {
        let size = TypeScale.body.size
        let widest = WaveMode.allCases.map { WaveModeLayout.titleWidth($0.label, size: size) }.max() ?? 0
        XCTAssertGreaterThan(widest, 60, "«Концентрация» — длинное слово, измерение что-то вернуло")
        // большой iPhone (430) с полями 20 — две колонки; SE с «Увеличенным» видом экрана (320 pt) — одна, названия не режутся.
        XCTAssertEqual(WaveModeLayout.columns(available: 430 - 40, widestTitle: widest), 2)
        XCTAssertEqual(WaveModeLayout.columns(available: 320 - 40, widestTitle: widest), 1)
    }

    func testLargerTypeNeedsMoreWidth() {
        let normal = WaveModeLayout.titleWidth("Концентрация", size: 16)
        let large = WaveModeLayout.titleWidth("Концентрация", size: 28)
        XCTAssertGreaterThan(large, normal * 1.5)
        XCTAssertEqual(WaveModeLayout.columns(available: 430 - 40, widestTitle: large), 1, "крупный шрифт — одна колонка")
    }

    func testNarrowPhoneUsesOneColumnForLargeTranslatedTitles() {
        let available: CGFloat = 320 - 2 * Theme.gutter
        for lang in Lang.allCases {
            let titles = WaveMode.allCases.map { I18n.translate($0.title, lang: lang) }
            XCTAssertEqual(titles.count, WaveMode.allCases.count)
            let widest = titles.map { WaveModeLayout.titleWidth($0, size: 28) }.max() ?? 0
            XCTAssertGreaterThan(widest, 70, lang.rawValue)
            XCTAssertEqual(WaveModeLayout.columns(available: available, widestTitle: widest), 1, lang.rawValue)
        }
    }

    func testRowsKeepEveryModeOnce() {
        for columns in [1, 2, 3] {
            let rows = WaveModeLayout.rows(WaveMode.allCases, columns: columns)
            XCTAssertEqual(rows.flatMap { $0 }, WaveMode.allCases, "колонок \(columns): все настроения по порядку")
            XCTAssertTrue(rows.dropLast().allSatisfy { $0.count == columns })
            XCTAssertTrue(rows.allSatisfy { !$0.isEmpty && $0.count <= columns })
        }
        XCTAssertEqual(WaveModeLayout.rows(WaveMode.allCases, columns: 2).count, 5)
        XCTAssertEqual(WaveModeLayout.rows(WaveMode.allCases, columns: 0).count, WaveMode.allCases.count, "ноль колонок — как одна")
    }

    // MARK: применение выбора

    func testModeAppliedOnlyWhenChanged() {
        XCTAssertNil(WaveModeLayout.modeToApply(picked: nil, current: .calm), "ничего не трогали — волну не перезапускать")
        XCTAssertNil(WaveModeLayout.modeToApply(picked: .calm, current: .calm), "выбрали то же — тоже")
        XCTAssertEqual(WaveModeLayout.modeToApply(picked: .focus, current: .calm), .focus)
    }

    // MARK: сохранение — тот же стор, что у шторки (`SettingsStore`, ключи `wave.mode` и `MixOptions`)

    private func suite() -> (name: String, defaults: UserDefaults) {
        let name = "wave-mode-sheet-\(UUID().uuidString)"
        return (name, UserDefaults(suiteName: name)!)
    }

    func testMoodAndOptionsSurviveReopen() {
        let (name, defaults) = suite()
        defer { defaults.removePersistentDomain(forName: name) }
        let first = SettingsStore(storage: defaults)
        // то, что делают `PlaybackEngine.setWaveMode` и кнопки `WaveOptionsRows`
        first.set("wave.mode", .string(WaveMode.focus.rawValue))
        first.set(MixOptions.discovery, .string("high"))
        first.set(MixOptions.language, .string("ru"))
        first.set(MixOptions.genre, .string("rap"))

        // «повторное открытие» — новое хранилище поверх тех же данных, как после перезапуска
        let second = SettingsStore(storage: defaults)
        XCTAssertEqual(WaveMode.stored(second.string("wave.mode")), .focus)
        XCTAssertEqual(MixOptions.normalize(MixOptions.discovery, second.string(MixOptions.discovery)), "high")
        XCTAssertEqual(MixOptions.normalize(MixOptions.language, second.string(MixOptions.language)), "ru")
        XCTAssertEqual(MixOptions.normalize(MixOptions.genre, second.string(MixOptions.genre)), "rap")
    }

    func testDefaultsWhenNothingSaved() {
        let (name, defaults) = suite()
        defer { defaults.removePersistentDomain(forName: name) }
        let store = SettingsStore(storage: defaults)
        XCTAssertEqual(WaveMode.stored(store.string("wave.mode")), .own)
        XCTAssertEqual(store.string(MixOptions.discovery), "medium")
        XCTAssertEqual(store.string(MixOptions.language), "any")
        XCTAssertEqual(store.string(MixOptions.genre), "any")
    }

    func testBrokenSavedValuesFallBackToDefaults() {
        let (name, defaults) = suite()
        defer { defaults.removePersistentDomain(forName: name) }
        let store = SettingsStore(storage: defaults)
        store.set("wave.mode", .string("new")) // старое «Незнакомое»
        store.set(MixOptions.discovery, .string("???"))
        store.set(MixOptions.language, .string("fr"))
        store.set(MixOptions.genre, .string("jazz"))
        XCTAssertEqual(WaveMode.stored(store.string("wave.mode")), .own)
        XCTAssertEqual(MixOptions.normalize(MixOptions.discovery, store.string(MixOptions.discovery)), "medium")
        XCTAssertEqual(MixOptions.normalize(MixOptions.language, store.string(MixOptions.language)), "any")
        XCTAssertEqual(MixOptions.normalize(MixOptions.genre, store.string(MixOptions.genre)), "any")
    }

    func testResetFiltersKeepsMoodAndDiscovery() {
        let (name, defaults) = suite()
        defer { defaults.removePersistentDomain(forName: name) }
        let store = SettingsStore(storage: defaults)
        store.set("wave.mode", .string("night"))
        store.set(MixOptions.discovery, .string("low"))
        store.set(MixOptions.language, .string("en"))
        store.set(MixOptions.genre, .string("rap"))
        MixOptions.resetFilters(store)
        XCTAssertEqual(store.string("wave.mode"), "night")
        XCTAssertEqual(store.string(MixOptions.discovery), "low")
        XCTAssertEqual(store.string(MixOptions.language), "any")
        XCTAssertEqual(store.string(MixOptions.genre), "any")
    }

    func testEveryMoodRoundTrips() {
        let (name, defaults) = suite()
        defer { defaults.removePersistentDomain(forName: name) }
        let store = SettingsStore(storage: defaults)
        for mode in WaveMode.allCases {
            store.set("wave.mode", .string(mode.rawValue))
            XCTAssertEqual(WaveMode.stored(SettingsStore(storage: defaults).string("wave.mode")), mode, mode.rawValue)
        }
    }
}
