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
        "appearance.style": "classic sonar echo signal edge tactile monolith custom",
        "appearance.title_style": "plain editorial", "appearance.anim_nav": "dot capsule plate inset",
        "appearance.anim_track": "classic echo signal edge tactile monolith fade",
        "appearance.anim_like": "classic echo signal edge tactile monolith pop",
        "appearance.progress_look": "line wave groove", "appearance.loading": "color ring",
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
        CustomStyles.key: .string("[]"), "audio.eq_presets": .string(""),
        "appearance.mini_background": .string("cover_color"), "appearance.corner_radius": .string("pill"),
        "appearance.cover_shape": .string("circle"), "appearance.progress_indicator": .string("ring")
    ]
    private static let readableKeys = flags.union(options.keys).union(ranges.keys).union(axisDefaults.keys).union([CustomStyles.key, "audio.eq_presets", "audio.eq", "player.pitch", "player.reverb"])
    static let keys = readableKeys.subtracting(RetiredAudioSettings.keys)

    // Те же оси и шрифты, что в settings_profile_v2_codec.rs. Никаких URL или имён файлов.
    private static let fonts = Set((
        "default|Segoe UI Variable Display|Bahnschrift|Segoe UI|Arial|Verdana|Trebuchet MS|" +
        "Inter Variable|Manrope Variable|Onest Variable|Golos Text Variable|Geologica Variable|Inter Tight Variable|Geist Variable|" +
        "Wix Madefor Display Variable|Commissioner Variable|Roboto Flex Variable|Montserrat Variable|Rubik Variable|Nunito Variable|" +
        "Raleway Variable|Exo 2 Variable|Comfortaa Variable|Jost Variable|Mulish Variable|Sofia Sans Variable|Sofia Sans Extra Condensed Variable|" +
        "Open Sans Variable|IBM Plex Sans Variable|Fira Sans|Ubuntu|PT Sans|Oswald Variable|Play|Lora Variable|Playfair Display Variable|" +
        "Literata Variable|Source Serif 4 Variable|Merriweather Variable|Noto Serif Variable|EB Garamond Variable|Cormorant Variable|" +
        "Spectral|PT Serif|Alice|Prata|Yeseva One|JetBrains Mono Variable|Geist Mono Variable|Fira Code Variable|Martian Mono Variable|" +
        "IBM Plex Mono|Source Code Pro Variable|Roboto Mono Variable|Ubuntu Mono|PT Mono|Cascadia Code|Consolas|Unbounded Variable|" +
        "Science Gothic Variable|Tektur Variable|Dela Gothic One|Russo One|Days One|Rubik Mono One|Pixelify Sans Variable|Press Start 2P|" +
        "Pacifico|Lobster|Caveat Variable|Amatic SC|Neucha|Marck Script"
    ).split(separator: "|").map(String.init))
    private static let axisDefaults = CustomStyleAxes.classic.settingValues

    private static func styleID(_ id: String) -> Bool {
        id.utf8.count == 6 && id.utf8.allSatisfy { (48...57).contains($0) || (97...122).contains($0) }
    }

    private struct SavedStyle: Codable {
        let style: CustomStyle
        init(_ style: CustomStyle) { self.style = style }
        init(from decoder: Decoder) throws {
            let error = CocoaError(.fileReadCorruptFile)
            var row = try decoder.unkeyedContainer()
            let id = try row.decode(String.self)
            let name = try row.decode(String.self)
            var axes = try row.nestedUnkeyedContainer()
            var values: [String: SettingValue] = [:]
            while !axes.isAtEnd {
                var pair = try axes.nestedUnkeyedContainer()
                let key = "appearance." + (try pair.decode(String.self))
                let value = try pair.decode(SettingValue.self)
                guard axisDefaults[key] != nil, pair.isAtEnd, values[key] == nil, valid(key, value) else { throw error }
                values[key] = value
            }
            guard row.isAtEnd, values.count == axisDefaults.count else { throw error }
            style = CustomStyle(id: id, name: name, axes: CustomStyleAxes(values: { values[$0] }))
        }
        func encode(to encoder: Encoder) throws {
            var row = encoder.unkeyedContainer()
            try row.encode(style.id)
            try row.encode(style.name)
            var axes = row.nestedUnkeyedContainer()
            let values = style.axes.settingValues
            for key in values.keys.sorted() {
                var pair = axes.nestedUnkeyedContainer()
                try pair.encode(String(key.dropFirst("appearance.".count)))
                try pair.encode(values[key])
            }
        }
    }

    private static func checkedStyles(_ raw: String) -> Bool {
        guard raw.utf8.count <= limit, let rows = try? JSONDecoder().decode([CustomStyle].self, from: Data(raw.utf8)),
              rows.count <= 64, let source = try? JSONValue(data: Data(raw.utf8)),
              source == CustomStyles.json(rows) else { return false }
        var ids: Set<String> = []
        let denied = CharacterSet.controlCharacters.union(CharacterSet(charactersIn: "/\\:@"))
        return rows.allSatisfy { item in
            styleID(item.id) && ids.insert(item.id).inserted && !item.name.isEmpty
                && item.name == CustomStyles.cleanName(item.name)
                && item.name.rangeOfCharacter(from: denied) == nil
                && item.axes.settingValues.allSatisfy { valid($0.key, $0.value) }
        }
    }

    private static func selectionExists(_ values: [String: SettingValue]) -> Bool {
        // При частичном импорте нельзя заменить каталог, оставив старую ссылку на стиль.
        guard case let .string(id) = values[LookKey.style] else { return values[CustomStyles.key] == nil }
        guard id.hasPrefix(CustomStyles.prefix) else { return true }
        guard case let .string(raw) = values[CustomStyles.key] else { return false }
        return CustomStyles.named(id, in: CustomStyles.decode(raw)) != nil
    }

    struct Preset: Codable {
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

    static func checked(_ presets: [Preset]) -> Bool {
        var names: Set<String> = []
        let denied = CharacterSet.controlCharacters.union(CharacterSet(charactersIn: "/\\:@"))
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
            if key == CustomStyles.key { return checkedStyles(s) }
            if key == LookKey.style, s.hasPrefix(CustomStyles.prefix) { return styleID(String(s.dropFirst(CustomStyles.prefix.count))) }
            if key == "appearance.font" || key == "appearance.font_display" { return fonts.contains(s) }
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
            if key == "appearance.icon_stroke" { return [1.5, 1.75, 2].contains(n) }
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
                guard readableKeys.contains(key), out[key] == nil else { throw error }
                let value: SettingValue
                if key == CustomStyles.key {
                    let styles = try pair.decode([SavedStyle].self)
                    value = .string(CustomStyles.encode(styles.map(\.style)))
                } else if key == EqualizerUserPresets.key {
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
            guard selectionExists(out) else { throw error }
            values = out.filter { !RetiredAudioSettings.keys.contains($0.key) }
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
                if key == CustomStyles.key, case let .string(raw) = values[key] {
                    try row.encode(CustomStyles.decode(raw).map(SavedStyle.init))
                } else if key == EqualizerUserPresets.key, case let .string(raw) = values[key] {
                    try row.encode(EqualizerUserPresets.parse(raw).map(Preset.init))
                } else if key == "audio.eq", case let .string(raw) = values[key] {
                    try row.encode(Equalizer.parse(raw))
                } else { try row.encode(values[key]) }
            }
        }
    }

    // JSONDecoder допускает запятую перед «]». Проверяем только синтаксис массива,
    // пропуская содержимое строк, включая экранированные кавычки в названиях стилей.
    static func hasTrailingComma(_ raw: String) -> Bool {
        var scalars = raw.unicodeScalars.makeIterator()
        var afterComma = false
        while let token = scalars.next() {
            switch token {
            case " ", "\t", "\r", "\n": continue
            case "\"":
                while let character = scalars.next(), character != "\"" {
                    if character == "\\" { _ = scalars.next() }
                }
            case "]" where afterComma: return true
            default: break
            }
            afterComma = token == ","
        }
        return false
    }

    static func decode(_ data: Data) -> [String: SettingValue]? {
        guard data.count <= limit, !data.starts(with: [0xef, 0xbb, 0xbf]), !data.contains(0),
              let raw = String(data: data, encoding: .utf8),
              !hasTrailingComma(raw) else { return nil }
        guard let values = try? JSONDecoder().decode(File.self, from: data).values else { return nil }
        return normalizeSurfaceAliases(values)
    }

    static let surfaceAliases: [String: String] = [
        LookKey.glass: PlayerSurfaceMaterial.key,
        LookKey.opacity: PlayerSurfacePreferences.opacityKey,
    ]

    /// Только для уже проверенных значений V2; также поддерживает локальные профили прежней сборки.
    static func normalizeSurfaceAliases(_ input: [String: SettingValue]) -> [String: SettingValue] {
        var values = input
        if values[LookKey.glass] == nil, case let .string(old)? = values[PlayerSurfaceMaterial.key] {
            values[LookKey.glass] = .bool(PlayerSurfaceMaterial.resolve(old) == .glass)
        }
        if values[LookKey.opacity] == nil, let old = values[PlayerSurfacePreferences.opacityKey] {
            values[LookKey.opacity] = old
        }
        return values
    }

    /// Совместимые поля есть в файле, но в предпросмотре показываем единственный реальный выбор.
    static func previewKeys(_ values: [String: SettingValue]) -> [String] {
        let aliases = Set(surfaceAliases.compactMap { canonical, old in values[canonical] == nil ? nil : old })
        return values.keys.filter { !aliases.contains($0) }.sorted()
    }

    @MainActor static func export(_ store: SettingsStore) throws -> Data {
        var values: [String: SettingValue] = [:]
        // Экспортируем действующий выбор в оба совместимых поля, а не неактивные старые значения.
        // Так файл остается читаемым прежним клиентом и не изменяет вид при повторном импорте.
        let material = PlayerSurfacePreferences.current(store)
        let surfaceValues: [String: SettingValue] = [
            LookKey.glass: .bool(material.material == .glass), LookKey.opacity: .int(material.opacity),
            PlayerSurfaceMaterial.key: .string(material.material.rawValue),
            PlayerSurfacePreferences.opacityKey: .int(material.opacity),
        ]
        let selected = store.string(LookKey.style)
        let style = CustomStyles.named(selected, in: CustomStyles.load(store))?.axes.settingValues
            ?? StylePreset.named(selected)?.axes ?? axisDefaults
        for key in keys {
            guard var value = surfaceValues[key] ?? store.value(key) ?? extra[key] ?? style[key] else { continue }
            if key == "audio.eq", case let .string(raw) = value { value = .string(Equalizer.encode(Equalizer.parse(raw))) }
            if valid(key, value) { values[key] = value }
            else if key == EqualizerUserPresets.key || key == CustomStyles.key || key == LookKey.style || axisDefaults[key] != nil {
                throw CocoaError(.fileWriteUnknown)
            }
        }
        guard selectionExists(values) else { throw CocoaError(.fileWriteUnknown) }
        let data = try JSONEncoder().encode(File(values))
        guard data.count <= limit else { throw CocoaError(.fileWriteUnknown) }
        return data
    }
}
