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

    @MainActor
    func testTransitionModeReadsTheSamePersistedProfileAsAudioSettings() throws {
        let suite = "player-sound-panel-\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let settings = SettingsStore(storage: defaults)
        settings.set("audio.blend", false)
        settings.set("audio.crossfade", .int(0))
        XCTAssertEqual(AudioTransitionControls.mode(in: settings), .normal)

        let crossfade = BlendPrefs.applyMode(.crossfade, crossfadeSec: 0)
        settings.set("audio.blend", crossfade.blend)
        settings.set("audio.crossfade", .int(Int(crossfade.crossfade)))
        XCTAssertEqual(AudioTransitionControls.mode(in: settings), .crossfade)
        XCTAssertEqual(PlayerPrefs.crossfade(settings), 6)

        settings.set("audio.blend_type", .string("filter"))
        let blend = BlendPrefs.applyMode(.blend, crossfadeSec: Double(PlayerPrefs.crossfade(settings)))
        settings.set("audio.blend", blend.blend)
        settings.set("audio.crossfade", .int(Int(blend.crossfade)))
        let reopened = SettingsStore(storage: defaults)
        XCTAssertEqual(AudioTransitionControls.mode(in: reopened), .blend)
        XCTAssertEqual(PlayerPrefs.crossfade(reopened), 6, "резервный кроссфейд сохранён")
        XCTAssertEqual(reopened.string("audio.blend_type"), "filter")

        let before = reopened.storedValues
        XCTAssertEqual(AudioTransitionControls.mode(in: reopened), .blend)
        XCTAssertEqual(reopened.storedValues, before, "показ панели не меняет настройки")
    }

    func testLeftAndRightSectionsHaveNativeLabelsForEveryLanguage() {
        XCTAssertEqual(PlayerSoundSection.allCases, [.equalizer, .blend])
        let labels = PlayerSoundSection.allCases.map(\.title)
        XCTAssertEqual(labels, ["Эквалайзер", "Переход"])
        for lang in Lang.allCases where lang != .ru {
            for key in ["Звук", "Следующий переход", "Другой момент", "К переходу", "Полосы эквалайзера",
                        "Выбор момента доступен до начала подготовки перехода во время воспроизведения."] + labels {
                XCTAssertEqual(I18n.lookup(key, lang: lang)?.lang, lang, "\(key): \(lang)")
            }
        }
    }
}
