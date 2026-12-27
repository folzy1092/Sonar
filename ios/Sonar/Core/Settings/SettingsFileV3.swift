import Foundation

/// Файл для переноса между устройствами. Общие ключи и известная пара оформления
/// применяются только локально. Незнакомые поля после проверки остаются в документе.
struct SettingsFileV3: Codable {
    struct Extras: Codable, Equatable, Sendable {
        var retained: [String: SettingValue] = [:]
        var preferred: [String] = []
    }

    struct Undo: Codable, Sendable {
        let before: [String: SettingValue]
        let applied: [String: SettingValue]
        let extras: Extras
    }

    struct Record: Codable, Sendable {
        var extras = Extras()
        var undo: Undo?
    }

    static let common = [Equalizer.gainsKey, Equalizer.enabledKey, EqualizerUserPresets.key, "appearance.animations"]
    static let countLimit = 64
    private static let styleKey = "x.appearance_style"
    private static let surfaceKey = "x.appearance_surface"
    static let appearance = [styleKey, surfaceKey]
    static let applicableKeys = Set(common + [LookKey.style] + (StylePreset.named("classic")?.axes.keys.map { $0 } ?? []))

    /// Неподдерживаемая половина пары оставляет обе части для следующего устройства.
    private static func expand(_ raw: [String: SettingValue]) -> [String: SettingValue]? {
        var values: [String: SettingValue] = [:]
        if let style = raw[styleKey] {
            guard case let .string(id) = style, let preset = StylePreset.named(id) else { return nil }
            values = preset.axes
            values[LookKey.style] = style
        }
        if let surface = raw[surfaceKey] { values[LookKey.surface] = surface }
        return values.allSatisfy { SettingsFileV2.valid($0.key, $0.value) } ? values : nil
    }

    @MainActor private static func appearanceFields(_ store: SettingsStore, _ extras: Extras) -> [String: SettingValue] {
        guard !appearance.contains(where: { extras.retained[$0] != nil }),
              let style = StylePreset.named(store.string(LookKey.style)),
              let surface = store.value(LookKey.surface), SettingsFileV2.valid(LookKey.surface, surface) else { return [:] }
        let requested = appearance.contains(where: extras.preferred.contains)
        // Обычный переброс аудиопрофиля между старыми клиентами не добавляет ему классическое оформление.
        if !requested, !extras.preferred.isEmpty, style.id == "classic", surface == .string("classic") { return [:] }
        var result = [surfaceKey: surface]
        let matches = style.axes.allSatisfy { key, value in
            guard key != LookKey.surface, let current = store.value(key) else { return true }
            // JSON восстанавливает 2.0 как целое число.
            if case let .double(n) = value, case let .int(i) = current { return Double(i) == n }
            return current == value
        }
        if matches { result[styleKey] = .string(style.id) }
        return result
    }
    private static let denied = ["token", "secret", "pass", "path", "auth", "email", "login", "user", "url", "key", "cookie"]

    let local: [String: SettingValue]
    let extras: Extras

    static func allowed(_ key: String, _ value: SettingValue) -> Bool {
        guard key.utf8.count <= 71,
              key.range(of: #"\A(x|windows|ios|android)\.[a-z][a-z0-9_.]{0,62}\z"#, options: .regularExpression) != nil,
              !denied.contains(where: { key.contains($0) }) else { return false }
        switch value {
        case .bool: return true
        case let .int(number): return (-1_000_000...1_000_000).contains(number)
        case let .string(text):
            return text.range(of: #"\A[a-z][a-z0-9_-]{0,23}\z"#, options: .regularExpression) != nil
        case .double: return false
        }
    }

    static func decode(_ data: Data) -> Self? {
        guard data.count <= SettingsFileV2.limit, !data.starts(with: [0xef, 0xbb, 0xbf]), !data.contains(0),
              let raw = String(data: data, encoding: .utf8), !SettingsFileV2.hasTrailingComma(raw) else { return nil }
        return try? JSONDecoder().decode(Self.self, from: data)
    }

    init(from decoder: Decoder) throws {
        let invalid = CocoaError(.fileReadCorruptFile)
        var file = try decoder.unkeyedContainer()
        guard try file.decode(String.self) == "sonarprefs", try file.decode(Int.self) == 3,
              try ["ios", "android", "windows"].contains(file.decode(String.self)) else { throw invalid }
        var rows = try file.nestedUnkeyedContainer()
        guard file.isAtEnd, !rows.isAtEnd else { throw invalid }
        var local: [String: SettingValue] = [:]
        var extras = Extras()
        while !rows.isAtEnd {
            var pair = try rows.nestedUnkeyedContainer()
            let key = try pair.decode(String.self)
            guard local.count + extras.retained.count < Self.countLimit,
                  local[key] == nil, extras.retained[key] == nil else { throw invalid }
            let value: SettingValue
            switch key {
            case Equalizer.gainsKey:
                let gains = try pair.decode([Double].self)
                guard gains.count == Equalizer.frequencies.count,
                      gains.allSatisfy({ Equalizer.clamp($0) == $0 }) else { throw invalid }
                value = .string(Equalizer.encode(gains))
            case EqualizerUserPresets.key:
                let presets = try pair.decode([SettingsFileV2.Preset].self)
                guard SettingsFileV2.checked(presets) else { throw invalid }
                value = .string(EqualizerUserPresets.encode(presets.map { .init(name: $0.name, gains: $0.gains) }))
            default:
                value = try pair.decode(SettingValue.self)
            }
            guard pair.isAtEnd else { throw invalid }
            if Self.common.contains(key) {
                guard SettingsFileV2.valid(key, value) else { throw invalid }
                extras.preferred.append(key)
                local[key] = value
            } else {
                guard Self.allowed(key, value) else { throw invalid }
                extras.retained[key] = value
            }
        }
        if let values = Self.expand(extras.retained) {
            for key in Self.appearance where extras.retained.removeValue(forKey: key) != nil {
                extras.preferred.append(key)
            }
            local.merge(values) { _, new in new }
        }
        self.local = local
        self.extras = extras
    }

    private init(local: [String: SettingValue], extras: Extras) {
        self.local = local
        self.extras = extras
    }

    func encode(to encoder: Encoder) throws {
        var file = encoder.unkeyedContainer()
        try file.encode("sonarprefs")
        try file.encode(3)
        try file.encode("ios")
        var rows = file.nestedUnkeyedContainer()
        var extended = extras.retained
        if extras.preferred.contains(Self.styleKey), let style = local[LookKey.style] { extended[Self.styleKey] = style }
        if extras.preferred.contains(Self.surfaceKey), let surface = local[LookKey.surface] { extended[Self.surfaceKey] = surface }
        for key in Self.common + extended.keys.sorted() {
            guard let value = local[key] ?? extended[key] else { continue }
            var pair = rows.nestedUnkeyedContainer()
            try pair.encode(key)
            if key == Equalizer.gainsKey, case let .string(raw) = value {
                try pair.encode(Equalizer.parse(raw))
            } else if key == EqualizerUserPresets.key, case let .string(raw) = value {
                try pair.encode(EqualizerUserPresets.parse(raw).map(SettingsFileV2.Preset.init))
            } else {
                try pair.encode(value)
            }
        }
    }

    @MainActor static func export(_ store: SettingsStore) throws -> Data {
        var extras = store.portableExtras
        let invalid = CocoaError(.fileWriteUnknown)
        guard extras.retained.count <= countLimit, extras.retained.allSatisfy({ allowed($0.key, $0.value) }) else {
            throw invalid
        }
        var local: [String: SettingValue] = [:]
        let preferred = Set(extras.preferred)
        let look = appearanceFields(store, extras)
        for key in appearance where preferred.contains(key) {
            if let value = look[key] { extras.retained[key] = value }
        }
        guard extras.retained.count + common.filter(preferred.contains).count <= countLimit else { throw invalid }
        let order = common.filter { preferred.contains($0) } + common.filter { !preferred.contains($0) }
        for key in order where local.count + extras.retained.count < countLimit {
            guard var value = store.value(key) ?? SettingsFileV2.extra[key] else { continue }
            if key == Equalizer.gainsKey, case let .string(raw) = value {
                value = .string(Equalizer.encode(Equalizer.parse(raw)))
            }
            guard SettingsFileV2.valid(key, value) else { throw invalid }
            local[key] = value
        }
        let complete = extras.retained.merging(look) { old, _ in old }
        if local.count + complete.count <= countLimit { extras.retained = complete }
        let data = try JSONEncoder().encode(Self(local: local, extras: extras))
        guard data.count <= SettingsFileV2.limit, !local.isEmpty || !extras.retained.isEmpty else { throw invalid }
        return data
    }
}
