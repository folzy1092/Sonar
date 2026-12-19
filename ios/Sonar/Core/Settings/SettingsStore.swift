import Foundation
import Observation

/// Значение настройки — JSON-совместимое, как `settings` в `docs/DB.md` (ключ `раздел.имя`).
enum SettingValue: Codable, Equatable, Sendable {
    case bool(Bool)
    case int(Int)
    case double(Double)
    case string(String)

    init(from decoder: Decoder) throws {
        let container = try decoder.singleValueContainer()
        if let value = try? container.decode(Bool.self) { self = .bool(value) }
        else if let value = try? container.decode(Int.self) { self = .int(value) }
        else if let value = try? container.decode(Double.self) { self = .double(value) }
        else { self = .string(try container.decode(String.self)) }
    }

    func encode(to encoder: Encoder) throws {
        var container = encoder.singleValueContainer()
        switch self {
        case let .bool(value): try container.encode(value)
        case let .int(value): try container.encode(value)
        case let .double(value): try container.encode(value)
        case let .string(value): try container.encode(value)
        }
    }
}

/// Настройки приложения: ключи и умолчания — те же, что в Windows (`windows/src/lib/settings.svelte.ts`,
/// `docs/SETTINGS.md`). Лежат в UserDefaults одним JSON, синк — `Core/Sync/`.
/// Сюда попадает только то, что можно синхронизировать: пара для подписи — в `SigningStore`.
@MainActor
@Observable
final class SettingsStore {
    static let shared = SettingsStore()

    /// Умолчания. Новый раздел — сначала строка в SETTINGS.md, потом сюда.
    /// Умолчания: общие здесь + по разделам (`SettingsDefaults+*.swift` — у каждого раздела свой файл).
    static let defaults: [String: SettingValue] = base
        .merging(SettingsDefaults.look) { a, _ in a }
        .merging(SettingsDefaults.player) { a, _ in a }
        .merging(SettingsDefaults.system) { a, _ in a }

    private static let base: [String: SettingValue] = [
        "update.auto_check": .bool(true),
        "update.channel": .string("stable"),
        "appearance.animations": .bool(true),
        // потолок качества Яндекса: low 192 · medium 256 · high 320 · lossless FLAC
        "audio.quality": .string("lossless"),
        // SoundCloud не подменять Яндексом по умолчанию: на Яндексе треки бывают заблюрены (решение 2026-11-17)
        "audio.sc_via_yandex": .bool(false),
        // «Авто похожие» после очереди, как в SoundCloud
        "general.similar_autoplay": .bool(true),
        // настроение Sonar Mix: own · fun · calm · sad · hard · night · sleep · popular · focus (`WaveMode`); старое `new` — own
        "wave.mode": .string("own"),
        "wave.discovery": .string("medium"),
        "wave.track_language": .string("any"),
        "wave.genre": .string("any"),
        // вкус по артистам «Чаще · Реже · Никогда» — объект JSON строкой (`ArtistPrefs`; на ПК — сам объект)
        "wave.artist_prefs": .string("{}"),
        // текст песни (SETTINGS.md «Текст песни»): rawValue `LyricsMode` / `LyricsSize` / `LyricsTextStyle` / `LyricsAnimation`
        "lyrics.mode": .string("words"),
        "lyrics.size": .string("L"),
        "lyrics.style": .string("blur"),
        "lyrics.animation": .string("normal"),
    ]

    private static let storageKey = "sonar.settings"
    private var values: [String: SettingValue]
    private var wavePickRevision = WavePickRevision()
    var waveOptionsRevision: UInt64 { wavePickRevision.value }
    @ObservationIgnored private let storage: UserDefaults

    init(storage: UserDefaults = .standard) {
        self.storage = storage
        if let data = storage.data(forKey: Self.storageKey),
           let saved = try? JSONDecoder().decode([String: SettingValue].self, from: data) {
            values = saved
        } else {
            values = [:]
        }
        observeWaveSettings()
    }

    private func observeWaveSettings() {
        wavePickRevision.observe((["wave.mode"] + MixOptions.keys).map { string($0) }.joined(separator: ":"))
    }

    func value(_ key: String) -> SettingValue? {
        values[key] ?? Self.defaults[key]
    }

    func bool(_ key: String) -> Bool {
        if case let .bool(value)? = value(key) { return value }
        return false
    }

    func string(_ key: String) -> String {
        if case let .string(value)? = value(key) { return value }
        return ""
    }

    /// Число (целое тоже читается); нет — 0.
    func double(_ key: String) -> Double {
        switch value(key) {
        case let .double(value)?: value
        case let .int(value)?: Double(value)
        default: 0
        }
    }

    func set(_ key: String, _ value: SettingValue) {
        values[key] = value
        if key == "wave.mode" || MixOptions.keys.contains(key) { observeWaveSettings() }
        if let data = try? JSONEncoder().encode(values) {
            storage.set(data, forKey: Self.storageKey)
        }
        onChange?(key)
    }

    /// Импорт изменяет снимок целиком до уведомления синка. Несвязанные ключи не переписываем.
    func apply(_ profile: SettingsProfile) {
        let changed = profile.updates.filter { value($0.key) != $0.value }
        guard !changed.isEmpty else { return }
        values.merge(changed) { _, next in next }
        observeWaveSettings()
        if let data = try? JSONEncoder().encode(values) {
            storage.set(data, forKey: Self.storageKey)
        }
        for key in changed.keys.sorted() { onChange?(key) }
    }

    /// «Сбросить настройки»: все значения — к умолчаниям (ключи без умолчания — тоже стираются).
    func reset() {
        values = [:]
        observeWaveSettings()
        storage.removeObject(forKey: Self.storageKey)
    }

    func set(_ key: String, _ value: Bool) {
        set(key, .bool(value))
    }

    // MARK: - Синк (`Core/Sync/StoreAdapters.swift`)

    /// Настройка поменялась (ключ) — журнал синка сверяет снимок.
    @ObservationIgnored var onChange: (@MainActor (String) -> Void)?

    /// Явно заданные значения, без умолчаний — то, что едет в синк.
    var storedValues: [String: SettingValue] { values }

    /// Убрать значение (пришло удаление) — снова действует умолчание.
    func remove(_ key: String) {
        guard values[key] != nil else { return }
        values[key] = nil
        if key == "wave.mode" || MixOptions.keys.contains(key) { observeWaveSettings() }
        if let data = try? JSONEncoder().encode(values) {
            storage.set(data, forKey: Self.storageKey)
        }
        onChange?(key)
    }
}
