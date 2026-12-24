import Foundation

/// Файл локальных переопределений. Ссылки продолжают использовать SettingsProfile v1.
enum SettingsFileV2 {
    static let limit = 65_536
    static let flags: Set<String> = [
        "appearance.animations", "appearance.cover_theme", "appearance.glass", "tabs.adapt", "tabs.collapse",
        "player.artist_avatars", "player.wave_why", "player.sleep_button", "player.pitch_linked",
        "audio.eq_enabled", "audio.gapless", "audio.normalize", "audio.blend", "audio.blend_key",
        "lyrics.reupload_display", "queue.preview", "queue.add_following", "general.similar_autoplay", "general.haptics"
    ]
    private static let gestures: [String: String] = {
        var options: [String: String] = [:]
        for context in GestureContext.allCases {
            for direction in SwipeDirection.allCases {
                options[Gestures.key(context, direction)] = context.allowed.map(\.rawValue).joined(separator: " ")
            }
        }
        for tap in CoverTap.allCases {
            options[Gestures.key(tap)] = CoverTap.allowed.map(\.rawValue).joined(separator: " ")
        }
        return options
    }()
    static let options = [
        "appearance.mode": "dark light system", "appearance.tint": "calm full duo",
        "appearance.cover_strength": "weak medium strong", "appearance.glass_type": "balance ultra no_blur",
        "appearance.tab_style": "standard rounded floating compact",
        "appearance.style": "classic sonar echo signal edge tactile monolith",
        "appearance.surface": "classic echo signal edge tactile monolith",
        "appearance.preset": "neutral amoled crimson nord sky mint violet blossom sakura terminal aqua sunset slate",
        "appearance.background": "standard cover_color cover",
        "appearance.mini_background": "cover_color cover theme", "appearance.corner_radius": "none soft rounded pill",
        "appearance.cover_shape": "circle rounded hidden",
        "appearance.progress_indicator": "none line fill ring line,fill line,ring fill,ring line,fill,ring",
        "player.style": "standard vinyl large", "player.surface_material": "matte glass",
        "player.background": "none cover_blur cover_color", "player.title_align": "left center right",
        "player.slider": "normal thin smooth wavy wave_bars", "player.play_button": "circle square clean",
        "queue.view": "normal extended", "general.restore": "none track queue", "general.add_position": "start end",
        "wave.mode": "own fun calm sad hard night sleep popular focus fresh", "wave.discovery": "low medium high",
        "wave.genre": "any rap", "wave.track_language": "any en ru",
        "lyrics.size": "S M L XL", "lyrics.mode": "words lines", "lyrics.style": "normal scale blur cinema shift",
        "lyrics.animation": "normal fade blur flip3d bounce wave float drift zoom ladder",
        "audio.quality": "low medium high max lossless", "audio.yt_quality": "normal high",
        "audio.on_interruption": "duck pause none", "audio.blend_type": "auto bass filter echo smooth drop",
        "audio.blend_timing": "auto cutLimit startBefore"
    ].merging(gestures) { current, _ in current }
    static let ranges = [
        "player.surface_opacity": 5...100, "appearance.opacity": 0...100,
        "appearance.bg_dim": 0...100, "appearance.bg_blur": 0...100,
        "audio.crossfade": 0...12, "audio.blend_cut": 0...45, "audio.blend_start_before": 1...45,
        "audio.blend_tempo": 0...12, "audio.space": 0...16, "audio.blend_length": 6...16
    ]
    static let extra: [String: SettingValue] = [
        "audio.eq_presets": .string(""),
        "appearance.mini_background": .string("cover_color"), "appearance.corner_radius": .string("pill"),
        "appearance.cover_shape": .string("circle"), "appearance.progress_indicator": .string("ring")
    ]
    static let keys = flags.union(options.keys).union(ranges.keys).union(["audio.eq_presets", "audio.eq", "player.pitch", "player.reverb"])
    private struct Preset: Codable {
        let name: String
        let gains: [Double]
        init(from decoder: Decoder) throws {
            var row = try decoder.unkeyedContainer()
            name = try row.decode(String.self)
            gains = try row.decode([Double].self)
            guard row.isAtEnd else { throw CocoaError(.fileReadCorruptFile) }
        }
        init(_ preset: Equalizer.Preset) { name = preset.name; gains = preset.gains }
        func encode(to encoder: Encoder) throws {
            var row = encoder.unkeyedContainer()
            try row.encode(name)
            try row.encode(gains)
        }
    }

    private static func checked(_ presets: [Preset]) -> Bool {
        var names: Set<String> = []
        let denied = CharacterSet.controlCharacters.union(CharacterSet(charactersIn: "/\\:@[]{}"))
        return presets.count <= 128 && presets.allSatisfy { p in
            (1...EqualizerUserPresets.maxName).contains(p.name.utf16.count)
                && p.name == p.name.trimmingCharacters(in: .whitespacesAndNewlines)
                && p.name.rangeOfCharacter(from: denied) == nil && names.insert(p.name).inserted
                && p.gains.count == 12 && p.gains.allSatisfy { Equalizer.clamp($0) == $0 }
        }
    }

    static func valid(_ key: String, _ value: SettingValue) -> Bool {
        switch value {
        case .bool: return flags.contains(key)
        case let .string(s):
            if key == EqualizerUserPresets.key {
                if s.isEmpty { return true }
                let parsed = EqualizerUserPresets.parse(s)
                guard checked(parsed.map(Preset.init)), let original = try? JSONSerialization.jsonObject(with: Data(s.utf8)) as? NSArray,
                      let canonical = try? JSONSerialization.jsonObject(with: Data(EqualizerUserPresets.encode(parsed).utf8)) as? NSArray else { return false }
                return original == canonical
            }
            if key == "audio.eq" { return s == Equalizer.encode(Equalizer.parse(s)) }
            return options[key]?.split(separator: " ").contains(Substring(s)) == true
        case let .int(n):
            if key == "audio.blend_length" { return [6, 10, 16].contains(n) }
            if let range = ranges[key] { return range.contains(n) }
            return valid(key, .double(Double(n)))
        case let .double(n):
            if key == "player.pitch" { return (-12...12).contains(n) }
            if key == "player.reverb" { return (0...1).contains(n) }
            guard let range = ranges[key], let i = Int(exactly: n), range.contains(i) else { return false }
            return valid(key, .int(i))
        }
    }

    private struct File: Codable {
        let values: [String: SettingValue]
        init(_ values: [String: SettingValue]) { self.values = values }
        init(from decoder: Decoder) throws {
            var header = try decoder.unkeyedContainer()
            let error = CocoaError(.fileReadCorruptFile)
            guard try header.decode(String.self) == "sonarprefs", try header.decode(Int.self) == 2,
                  try header.decode(String.self) == "ios" else { throw error }
            var rows = try header.nestedUnkeyedContainer()
            guard header.isAtEnd, !rows.isAtEnd else { throw error }
            var out: [String: SettingValue] = [:]
            while !rows.isAtEnd {
                var pair = try rows.nestedUnkeyedContainer()
                let key = try pair.decode(String.self)
                guard keys.contains(key), out[key] == nil else { throw error }
                let value: SettingValue
                if key == EqualizerUserPresets.key {
                    let presets = try pair.decode([Preset].self)
                    guard checked(presets) else { throw error }
                    value = .string(EqualizerUserPresets.encode(presets.map { .init(name: $0.name, gains: $0.gains) }))
                } else if key == "audio.eq" {
                    let gains = try pair.decode([Double].self)
                    guard gains.count == 12, gains.allSatisfy({ (-12...12).contains($0) && Equalizer.clamp($0) == $0 }) else { throw error }
                    value = .string(Equalizer.encode(gains))
                } else { value = try pair.decode(SettingValue.self) }
                guard pair.isAtEnd, valid(key, value) else { throw error }
                out[key] = value
            }
            values = out
        }
        func encode(to encoder: Encoder) throws {
            var header = encoder.unkeyedContainer()
            try header.encode("sonarprefs")
            try header.encode(2)
            try header.encode("ios")
            var rows = header.nestedUnkeyedContainer()
            for key in values.keys.sorted() {
                var row = rows.nestedUnkeyedContainer()
                try row.encode(key)
                if key == EqualizerUserPresets.key, case let .string(raw) = values[key] {
                    try row.encode(EqualizerUserPresets.parse(raw).map(Preset.init))
                } else if key == "audio.eq", case let .string(raw) = values[key] {
                    try row.encode(Equalizer.parse(raw))
                } else { try row.encode(values[key]) }
            }
        }
    }

    static func decode(_ data: Data) -> [String: SettingValue]? {
        guard data.count <= limit, !data.starts(with: [0xef, 0xbb, 0xbf]), !data.contains(0),
              let raw = String(data: data, encoding: .utf8),
              raw.range(of: #",\s*\]"#, options: .regularExpression) == nil else { return nil }
        return try? JSONDecoder().decode(File.self, from: data).values
    }

    @MainActor static func export(_ store: SettingsStore) throws -> Data {
        var values: [String: SettingValue] = [:]
        for key in keys {
            guard var value = store.value(key) ?? extra[key] else { continue }
            if key == "audio.eq", case let .string(raw) = value { value = .string(Equalizer.encode(Equalizer.parse(raw))) }
            if key == EqualizerUserPresets.key && !valid(key, value) { throw CocoaError(.fileWriteUnknown) }
            if valid(key, value) { values[key] = value }
        }
        let data = try JSONEncoder().encode(File(values))
        guard data.count <= limit else { throw CocoaError(.fileWriteUnknown) }
        return data
    }
}
