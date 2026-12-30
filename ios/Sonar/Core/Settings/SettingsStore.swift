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
    static let shared = SettingsStore(owner: {
        let account = AccountStore.shared
        guard let id = account.user?.id else { return "guest" }
        return "user." + Data(((account.apiBaseURL?.absoluteString ?? "") + "\n" + id).utf8).base64EncodedString()
    })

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
    private var values: [String: SettingValue] {
        didSet {
            if values["privacy.room_visible"] != oldValue["privacy.room_visible"] ||
                values["privacy.now_playing"] != oldValue["privacy.now_playing"] {
                roomVisibilityRevision? &+= 1
            }
        }
    }
    /// При первом запуске действуют умолчания. Нечитаемые настройки не подтверждают видимость комнаты.
    private(set) var roomVisibilityRevision: UInt64? = 0
    // Отмечаем и краткий уход с сервера A на B с последующим возвратом на A.
    private(set) var serverRevision: UInt64 = 0
    private func serverSetting(_ key: String) -> Bool {
        key == "server.enabled" || key == "server.url"
    }

    private var wavePickRevision = WavePickRevision()
    var waveOptionsRevision: UInt64 { wavePickRevision.value }
    @ObservationIgnored private let storage: UserDefaults

    @ObservationIgnored private let owner: @MainActor () -> String
    @ObservationIgnored private var cachedScope = ""
    @ObservationIgnored private var cachedOverrides: [String: SettingValue] = [:]
    @ObservationIgnored private var portable = SettingsFileV3.Record()
    private var overlayRevision = 0
    private var folderRevision = 0

    init(storage: UserDefaults = .standard, owner: @escaping @MainActor () -> String = { "guest" }) {
        self.owner = owner
        self.storage = storage
        if let data = storage.data(forKey: Self.storageKey),
           let saved = try? JSONDecoder().decode([String: SettingValue].self, from: data) {
            values = saved.filter { !RetiredAudioSettings.keys.contains($0.key) }
        } else {
            values = [:]
            if storage.object(forKey: Self.storageKey) != nil { roomVisibilityRevision = nil }
        }
        // При создании shared ещё может инициализироваться AccountStore.
        wavePickRevision.observe((["wave.mode"] + MixOptions.keys).map { key in
            if case let .string(s) = values[key] ?? Self.defaults[key] { return s }
            return ""
        }.joined(separator: ":"))
    }

    private var overrides: [String: SettingValue] {
        _ = overlayRevision
        let scope = "sonar.local.profile.2." + owner()
        if scope != cachedScope {
            cachedScope = scope
            let saved = storage.data(forKey: scope).flatMap {
                try? JSONDecoder().decode([String: SettingValue].self, from: $0)
            }?.filter { SettingsFileV2.keys.contains($0.key) && SettingsFileV2.valid($0.key, $0.value) } ?? [:]
            cachedOverrides = SettingsFileV2.normalizeSurfaceAliases(saved)
            portable = storage.data(forKey: scope + ".portable").flatMap {
                try? JSONDecoder().decode(SettingsFileV3.Record.self, from: $0)
            } ?? .init()
        }
        return cachedOverrides
    }

    var hasLocalProfile: Bool { !overrides.isEmpty || !portable.extras.retained.isEmpty }

    var portableExtras: SettingsFileV3.Extras {
        _ = overrides
        return portable.extras
    }

    var canUndoPortable: Bool {
        _ = overrides
        return portable.undo != nil
    }

    private func savePortable(_ record: SettingsFileV3.Record) {
        portable = record
        let key = cachedScope + ".portable"
        if record.undo == nil, record.extras == .init() { storage.removeObject(forKey: key) }
        else if let data = try? JSONEncoder().encode(record) { storage.set(data, forKey: key) }
        overlayRevision &+= 1
    }

    /// Явная правка после импорта имеет приоритет над отменой. Значения
    /// из других аккаунтов не читаем даже при повторном открытии настроек.
    func undoPortable() {
        var next = overrides
        guard let undo = portable.undo else { return }
        for (key, value) in undo.applied where SettingsFileV3.applicableKeys.contains(key) && next[key] == value {
            if let previous = undo.before[key], SettingsFileV2.valid(key, previous) { next[key] = previous }
            else { next[key] = nil }
        }
        savePortable(.init(extras: undo.extras))
        saveOverrides(next)
    }

    private func saveOverrides(_ next: [String: SettingValue]) {
        guard let data = try? JSONEncoder().encode(next) else { return }
        if next.isEmpty { storage.removeObject(forKey: cachedScope) }
        else { storage.set(data, forKey: cachedScope) }
        cachedOverrides = next
        overlayRevision &+= 1
    }

    func clearProfile() {
        guard hasLocalProfile || canUndoPortable else { return }
        savePortable(.init())
        saveOverrides([:])
        observeWaveSettings()
    }

    private func observeWaveSettings() {
        wavePickRevision.observe((["wave.mode"] + MixOptions.keys).map { string($0) }.joined(separator: ":"))
    }

    // Синк видит только обычные имена двух ключей текущего владельца. Старый
    // неподписанный снимок не переносим в первый вошедший аккаунт.
    private static let releasePrefix = "local.releases.v2."
    private static let releaseKeys: Set<String> = ["notify.releases_seen", "notify.releases_toasted"]
    var releaseOwner: String { owner() }
    private func localKey(_ key: String) -> String {
        guard Self.releaseKeys.contains(key) else { return key }
        let scope = owner()
        return scope == "guest" ? key : Self.releasePrefix + scope + "." + key
    }

    /// Явное эффективное значение: локальный профиль выше основного хранилища, без умолчаний.
    /// `storedValues` по-прежнему только основное хранилище для синхронизации.
    func explicitValue(_ key: String) -> SettingValue? {
        if SettingsFileV2.keys.contains(key), let local = overrides[key] { return local }
        return values[localKey(key)]
    }

    func value(_ key: String) -> SettingValue? {
        explicitValue(key) ?? Self.defaults[key]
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

    func set(_ key: String, _ value: SettingValue, fromSync: Bool = false) {
        guard !RetiredAudioSettings.keys.contains(key) else { return }
        if !fromSync, SettingsFileV2.keys.contains(key) {
            let alias = SettingsFileV2.surfaceAliases[key]
            if overrides[key] != nil || alias.flatMap({ overrides[$0] }) != nil {
                // Явная правка общего поля отменяет и прежнее локальное переопределение-алиас,
                // иначе при следующем запуске оно ошибочно восстановило бы старое значение.
                saveOverrides(overrides.filter { $0.key != key && $0.key != alias })
            }
        }
        let changedServer = serverSetting(key) && values[key] != value
        values[localKey(key)] = value
        if changedServer { serverRevision &+= 1 }
        if key == "wave.mode" || MixOptions.keys.contains(key) { observeWaveSettings() }
        if let data = try? JSONEncoder().encode(values) {
            storage.set(data, forKey: Self.storageKey)
        }
        onChange?(key)
    }

    /// Импорт изменяет снимок целиком до уведомления синка. Несвязанные ключи не переписываем.
    @discardableResult
    func apply(_ profile: SettingsProfile) -> Bool {
        if let local = profile.local {
            let prior = overrides
            if var extras = profile.portable {
                var retained = portable.extras.retained
                if SettingsFileV3.appearance.contains(where: { extras.retained[$0] != nil || extras.preferred.contains($0) }) {
                    for key in SettingsFileV3.appearance { retained[key] = nil }
                }
                extras.retained = retained.merging(extras.retained) { _, new in new }
                guard extras.retained.count + extras.preferred.count <= SettingsFileV3.countLimit else { return false }
                let undo = SettingsFileV3.Undo(before: prior.filter { local[$0.key] != nil },
                                                applied: local, extras: portable.extras)
                savePortable(.init(extras: extras, undo: undo))
            }
            saveOverrides(prior.merging(local) { _, new in new })
            observeWaveSettings()
            return true
        }
        if hasLocalProfile { saveOverrides(overrides.filter { profile.updates[$0.key] == nil }) }
        let changed = profile.updates.filter { value($0.key) != $0.value }
        guard !changed.isEmpty else { return true }
        values.merge(changed) { _, next in next }
        if changed.keys.contains(where: { serverSetting($0) }) { serverRevision &+= 1 }
        observeWaveSettings()
        if let data = try? JSONEncoder().encode(values) {
            storage.set(data, forKey: Self.storageKey)
        }
        for key in changed.keys.sorted() { onChange?(key) }
        return true
    }

    /// «Сбросить настройки»: все значения — к умолчаниям (ключи без умолчания — тоже стираются).
    func reset() {
        clearProfile()
        let changedServer = values.keys.contains(where: { serverSetting($0) })
        if roomVisibilityRevision == nil { roomVisibilityRevision = 0 }
        values = [:]
        if changedServer { serverRevision &+= 1 }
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
    var storedValues: [String: SettingValue] {
        var snapshot = values.filter { !$0.key.hasPrefix(Self.releasePrefix) }
        for key in Self.releaseKeys { snapshot[key] = values[localKey(key)] }
        return snapshot
    }

    /// Убрать значение (пришло удаление) — снова действует умолчание.
    func remove(_ key: String) {
        guard values[localKey(key)] != nil else { return }
        values[localKey(key)] = nil
        if serverSetting(key) { serverRevision &+= 1 }
        if key == "wave.mode" || MixOptions.keys.contains(key) { observeWaveSettings() }
        if let data = try? JSONEncoder().encode(values) {
            storage.set(data, forKey: Self.storageKey)
        }
        onChange?(key)
    }
}

extension SettingsStore {
    // Вне общих настроек: сброс интерфейса и перенос аудиопрофиля не затрагивают организацию библиотеки.
    var folderOwner: String { owner() }
    private var folderStorageKey: String { "sonar.library.folders.v1." + folderOwner }

    var folderRows: [String: String] {
        _ = folderRevision
        guard let data = storage.data(forKey: folderStorageKey),
              let rows = try? JSONDecoder().decode([String: String].self, from: data) else { return [:] }
        return rows.filter { LibraryFolders.Field($0.key)?.accepts($0.value) == true }
    }

    @discardableResult
    private func storeFolders(_ rows: [String: String], changes: [String]) -> Bool {
        guard let data = try? JSONEncoder().encode(rows) else { return false }
        storage.set(data, forKey: folderStorageKey)
        folderRevision &+= 1
        for key in changes { onChange?(key) }
        return true
    }

    func applyFolderEdit(_ edit: LibraryFolders.Edit, owner: String) -> Bool {
        guard owner == folderOwner, let updated = LibraryFolders(folderRows).applying(edit) else { return false }
        return storeFolders(updated, changes: edit.after.keys.map(\.key).sorted())
    }

    func applyFolderSync(_ key: String, value: String?, owner: String) -> Bool {
        guard owner == folderOwner, let field = LibraryFolders.Field(key), field.accepts(value ?? "") else { return false }
        var rows = folderRows
        if rows[key] == value { return true }
        rows[key] = value
        return storeFolders(rows, changes: [key])
    }
}
