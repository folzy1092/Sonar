import Foundation

/// Свои теги настроения на треке («Бег», «Работа», «Ночь»…): ставятся в шторке трека, лежат в
/// `library.sqlite` → `track_prefs.moods` и едут синком в `track_pref` полем `moods` (массив ключей).
/// Sonar Mix и умные плейлисты верят им сильнее жанра (`WaveMath.moodScore`, `SmartCondition.mood`).
/// **Правила менять во всех трёх местах** — ПК `windows/src/lib/track-moods.ts` и
/// `windows/src-tauri/src/store/track_moods.rs`, iPhone — этот файл.
enum TrackMoods {
    /// Ключи в порядке показа.
    static let keys = ["run", "work", "night", "sleep", "chill", "sad", "party"]

    /// Свой тег подходит настроению — сильнее любого совпадения по жанру (`moodFit` не выше 2.2).
    static let ownFit = 3.0
    /// Свои теги есть, но все про другое — трек точно не под это настроение.
    static let ownMiss = -1.5

    /// Каким настроениям Sonar Mix (`WaveMode.rawValue`) подходит тег.
    static func modes(of tag: String) -> [String] {
        switch tag {
        case "run": ["hard", "fun"]
        case "work": ["focus"]
        case "night": ["night"]
        case "sleep": ["sleep"]
        case "chill": ["calm"]
        case "sad": ["sad"]
        case "party": ["fun", "popular"]
        default: []
        }
    }

    static func isKey(_ s: String) -> Bool { keys.contains(s) }

    static func fits(_ tag: String, _ mode: String) -> Bool { modes(of: tag).contains(mode) }

    /// Только известные ключи, без повторов, в порядке `keys`.
    static func normalize(_ list: [String]) -> [String] {
        keys.filter(list.contains)
    }

    /// Поставить или снять тег — новый список, исходный не меняется.
    static func toggle(_ list: [String], _ key: String) -> [String] {
        list.contains(key) ? normalize(list.filter { $0 != key }) : normalize(list + [key])
    }

    /// Значение из синка: массив строк (чужое — мимо).
    static func fromSync(_ v: JSONValue) -> [String] {
        guard case let .array(items) = v else { return [] }
        return normalize(items.compactMap(\.string))
    }

    static func toSync(_ list: [String]) -> JSONValue {
        let keys = normalize(list)
        return keys.isEmpty ? .null : .array(keys.map(JSONValue.string))
    }

    /// Подпись тега — ключ `t()` с контекстом (как на ПК).
    @MainActor
    static func label(_ key: String) -> String {
        switch key {
        case "run": t("тег::Бег")
        case "work": t("тег::Работа")
        case "night": t("тег::Ночь")
        case "sleep": t("тег::Сон")
        case "chill": t("тег::Отдых")
        case "sad": t("тег::Грусть")
        case "party": t("тег::Вечеринка")
        default: key
        }
    }
}
