import Foundation

/// Файл для переноса между устройствами. Только четыре общих ключа имеют
/// поведение на телефоне. Остальные проходят отдельную проверку для повторного
/// экспорта и никогда не попадают в настройки воспроизведения или синк.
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
        for key in Self.common + extras.retained.keys.sorted() {
            guard let value = local[key] ?? extras.retained[key] else { continue }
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
        let extras = store.portableExtras
        let invalid = CocoaError(.fileWriteUnknown)
        guard extras.retained.count <= countLimit, extras.retained.allSatisfy({ allowed($0.key, $0.value) }) else {
            throw invalid
        }
        var local: [String: SettingValue] = [:]
        let preferred = Set(extras.preferred)
        let order = common.filter { preferred.contains($0) } + common.filter { !preferred.contains($0) }
        for key in order where local.count + extras.retained.count < countLimit {
            guard var value = store.value(key) ?? SettingsFileV2.extra[key] else { continue }
            if key == Equalizer.gainsKey, case let .string(raw) = value {
                value = .string(Equalizer.encode(Equalizer.parse(raw)))
            }
            guard SettingsFileV2.valid(key, value) else { throw invalid }
            local[key] = value
        }
        let data = try JSONEncoder().encode(Self(local: local, extras: extras))
        guard data.count <= SettingsFileV2.limit, !local.isEmpty || !extras.retained.isEmpty else { throw invalid }
        return data
    }
}
