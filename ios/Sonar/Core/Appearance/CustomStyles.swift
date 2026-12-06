import Foundation

// Свои стили (Вид → Стиль → «Сохранить как свой стиль», настройка `appearance.custom_styles`).
// Формат — тот же, что на ПК (`windows/src/theme/style.ts` `CustomStyle`): массив
// `[{ "id": "k3j9x2", "name": "Мой", "axes": { "surface": "monolith", "font": "Golos Text Variable",
// "font_display": "Unbounded Variable", "title_style": "plain", "icon_stroke": 2, "anim_track": "edge",
// "anim_like": "signal", "anim_nav": "dot", "progress_look": "line", "loading": "color" } }]`.
// Стиль выбирается значением `appearance.style` = `custom:<id>`. ПК кладёт массив объектов, `SettingValue`
// массивов не хранит — на телефоне это тот же JSON строкой, а синк (`SettingsSyncAdapter`) переводит
// строку ⇄ массив (как `wave.artist_prefs`).
// Менять в обоих местах: правило формата и id — здесь и в `theme/style.ts` (`newCustom`, `matchStyle`).
// Применяется на телефоне только поверхность (`surface`); остальные оси пишутся как есть, чтобы стиль
// доехал до ПК целым (см. `StylePreset.axes`).

/// Оси стиля — как `StyleAxes` на ПК. Строки не проверяются по списку: чужое значение доезжает до ПК
/// без изменений.
struct CustomStyleAxes: Codable, Equatable, Sendable {
    var surface: String
    var font: String
    var fontDisplay: String
    var titleStyle: String
    var iconStroke: Double
    var animTrack: String
    var animLike: String
    var animNav: String
    var progressLook: String
    var loading: String

    enum CodingKeys: String, CodingKey {
        case surface, font
        case fontDisplay = "font_display"
        case titleStyle = "title_style"
        case iconStroke = "icon_stroke"
        case animTrack = "anim_track"
        case animLike = "anim_like"
        case animNav = "anim_nav"
        case progressLook = "progress_look"
        case loading
    }

    /// Оси готового стиля.
    init(preset: StylePreset) {
        surface = preset.surface.rawValue
        font = preset.font
        fontDisplay = preset.fontDisplay
        titleStyle = "plain"
        iconStroke = preset.iconStroke
        animTrack = preset.animTrack
        animLike = preset.animLike
        animNav = preset.animNav
        progressLook = preset.progressLook
        loading = preset.loading
    }

    /// Недостающая ось берётся из «Классики» — запись с чужой версии не пропадает целиком.
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        let base = Self.classic
        func text(_ key: CodingKeys, _ fallback: String) -> String {
            let raw = try? c.decodeIfPresent(String.self, forKey: key)
            return raw.flatMap { $0.isEmpty ? nil : $0 } ?? fallback
        }
        surface = text(.surface, base.surface)
        font = text(.font, base.font)
        fontDisplay = text(.fontDisplay, base.fontDisplay)
        titleStyle = text(.titleStyle, base.titleStyle)
        iconStroke = (try? c.decodeIfPresent(Double.self, forKey: .iconStroke)) ?? base.iconStroke
        animTrack = text(.animTrack, base.animTrack)
        animLike = text(.animLike, base.animLike)
        animNav = text(.animNav, base.animNav)
        progressLook = text(.progressLook, base.progressLook)
        loading = text(.loading, base.loading)
    }

    static let classic = CustomStyleAxes(preset: StylePreset.all[0])

    /// Ключи настроек и значения, как пишет ПК `theme.applyStyle` (и `StylePreset.axes`).
    var settingValues: [String: SettingValue] {
        [
            LookKey.surface: .string(surface),
            "appearance.font": .string(font),
            "appearance.font_display": .string(fontDisplay),
            "appearance.title_style": .string(titleStyle),
            "appearance.icon_stroke": .double(iconStroke),
            "appearance.anim_track": .string(animTrack),
            "appearance.anim_like": .string(animLike),
            "appearance.anim_nav": .string(animNav),
            "appearance.progress_look": .string(progressLook),
            "appearance.loading": .string(loading),
        ]
    }

    /// Оси по значениям настроек: чего нет — из «Классики».
    init(values: (String) -> SettingValue?) {
        let base = Self.classic
        func text(_ key: String, _ fallback: String) -> String {
            if case let .string(v)? = values(key), !v.isEmpty { return v }
            return fallback
        }
        surface = text(LookKey.surface, base.surface)
        font = text("appearance.font", base.font)
        fontDisplay = text("appearance.font_display", base.fontDisplay)
        titleStyle = text("appearance.title_style", base.titleStyle)
        switch values("appearance.icon_stroke") {
        case let .double(v)?: iconStroke = v
        case let .int(v)?: iconStroke = Double(v)
        default: iconStroke = base.iconStroke
        }
        animTrack = text("appearance.anim_track", base.animTrack)
        animLike = text("appearance.anim_like", base.animLike)
        animNav = text("appearance.anim_nav", base.animNav)
        progressLook = text("appearance.progress_look", base.progressLook)
        loading = text("appearance.loading", base.loading)
    }
}

/// Свой сохранённый стиль.
struct CustomStyle: Codable, Equatable, Identifiable, Sendable {
    var id: String
    var name: String
    var axes: CustomStyleAxes

    /// Значение `appearance.style` этого стиля: `custom:<id>`.
    var styleID: String { CustomStyles.prefix + id }

    /// Поверхность, которую телефон умеет рисовать; незнакомая — «Классика».
    var surface: Surface { Surface(rawValue: axes.surface) ?? .classic }
}

enum CustomStyles {
    static let key = "appearance.custom_styles"
    static let prefix = "custom:"
    static let nameLimit = 40

    /// Имя к сохранению: без пробелов по краям, не длиннее 40 знаков (ПК `newCustom`).
    static func cleanName(_ raw: String) -> String {
        String(raw.trimmingCharacters(in: .whitespacesAndNewlines).prefix(nameLimit))
    }

    static func normalized(_ list: [CustomStyle]) -> [CustomStyle] {
        var seen = Set<String>()
        return list.compactMap { item in
            let id = item.id.trimmingCharacters(in: .whitespacesAndNewlines)
            let name = cleanName(item.name)
            guard !id.isEmpty, !name.isEmpty, !seen.contains(id) else { return nil }
            seen.insert(id)
            return CustomStyle(id: id, name: name, axes: item.axes)
        }
    }

    /// Разбор JSON-массива (так его хранит ПК и так он приходит синком).
    static func parse(_ json: JSONValue?) -> [CustomStyle] {
        switch json {
        case let .array(items)?:
            // запись, которую не удалось разобрать, пропускается, остальные читаются
            return normalized(items.compactMap { $0.decode(CustomStyle.self) })
        case let .string(raw)?:
            return decode(raw)
        default:
            return []
        }
    }

    /// Разбор строки с JSON-массивом (так лежит на телефоне). Мусор — пустой список.
    static func decode(_ raw: String) -> [CustomStyle] {
        guard let data = raw.data(using: .utf8), let json = try? JSONValue(data: data), json.array != nil else { return [] }
        return parse(json)
    }

    /// Массив для синка — тот же вид, что пишет ПК.
    static func json(_ list: [CustomStyle]) -> JSONValue {
        .array(list.map { JSONValue.encode($0) })
    }

    /// Строка для `SettingValue.string` на телефоне.
    static func encode(_ list: [CustomStyle]) -> String {
        guard let data = try? JSONEncoder().encode(list) else { return "[]" }
        return String(decoding: data, as: UTF8.self)
    }

    /// Новый стиль с уникальным id из шести знаков 0–9a–z (ПК `newCustom`); пустое имя — `fallbackName`.
    /// `random` отдаёт число от 0 до 1 (в тестах подставляется своё).
    static func make(name: String, fallbackName: String, axes: CustomStyleAxes, existing: [CustomStyle],
                     random: () -> Double = { Double.random(in: 0 ..< 1) }) -> CustomStyle {
        let clean = cleanName(name)
        var id = ""
        repeat {
            let n = Int(min(0.999_999_999, max(0, random())) * 2_176_782_336.0) // 36^6
            let digits = String(n, radix: 36)
            id = String(repeating: "0", count: max(0, 6 - digits.count)) + digits
        } while existing.contains(where: { $0.id == id })
        return CustomStyle(id: id, name: clean.isEmpty ? cleanName(fallbackName) : clean, axes: axes)
    }

    /// Свой стиль по значению `appearance.style` (`custom:<id>`).
    static func named(_ styleID: String, in list: [CustomStyle]) -> CustomStyle? {
        guard styleID.hasPrefix(prefix) else { return nil }
        return list.first { $0.styleID == styleID }
    }

    static func removing(_ styleID: String, from list: [CustomStyle]) -> [CustomStyle] {
        list.filter { $0.styleID != styleID }
    }

    // MARK: Настройки

    @MainActor
    static func load(_ settings: SettingsStore) -> [CustomStyle] {
        decode(settings.string(key))
    }

    @MainActor
    private static func store(_ list: [CustomStyle], _ settings: SettingsStore) {
        settings.set(key, .string(encode(list)))
    }

    /// Оси, которые сейчас стоят в настройках.
    @MainActor
    static func currentAxes(_ settings: SettingsStore) -> CustomStyleAxes {
        CustomStyleAxes(values: { settings.value($0) })
    }

    /// Сохранить текущие оси своим стилем и выбрать его (ПК `theme.saveStyle`).
    @MainActor
    @discardableResult
    static func save(name: String, fallbackName: String, _ settings: SettingsStore) -> CustomStyle {
        let list = load(settings)
        let own = make(name: name, fallbackName: fallbackName, axes: currentAxes(settings), existing: list)
        store(list + [own], settings)
        settings.set(LookKey.style, .string(own.styleID))
        return own
    }

    /// Выбрать свой стиль: ставит все оси (ПК `theme.applyStyle`).
    @MainActor
    static func apply(_ own: CustomStyle, _ settings: SettingsStore) {
        for (key, value) in own.axes.settingValues { settings.set(key, value) }
        settings.set(LookKey.style, .string(own.styleID))
    }

    /// Удалить; если он был выбран — стиль становится «Свой» без сохранения (ПК `theme.deleteStyle`).
    @MainActor
    static func delete(_ styleID: String, _ settings: SettingsStore) {
        store(removing(styleID, from: load(settings)), settings)
        if settings.string(LookKey.style) == styleID { settings.set(LookKey.style, .string("custom")) }
    }
}
