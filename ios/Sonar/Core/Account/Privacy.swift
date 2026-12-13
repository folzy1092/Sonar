import Foundation

// Аккаунт → Приватность (решение владельца 2026-11-18), порт ПК `lib/public-profile.ts` и
// `pages/settings/Privacy.svelte`: кто что видит по ссылке на профиль и кто может позвать в друзья.
// Это настройки `privacy.*` (docs/SETTINGS.md), едут синком; публичный профиль сервер отдаёт по тем же ключам.
// `privacy.hidden_playlists` (скрыть один плейлист, меню плейлиста → «Скрыть от других») — массив id на ПК, на iPhone
// JSON-строка (`HiddenPlaylists`), синк переводит её в массив и обратно (`SettingsSyncAdapter`).
// Менять в обоих местах: Android — `android/app/src/main/java/com/folzy/sonar/core/account/Privacy.kt` (+ `core/sync/PrivacySync.kt`).

/// Кому открыт раздел профиля.
enum Audience: String, CaseIterable, Sendable, Identifiable {
    case everyone, friends, nobody

    var id: String { rawValue }

    /// Ключ перевода (`t(...)`).
    var title: String {
        switch self {
        case .everyone: "Все"
        case .friends: "Друзья"
        case .nobody: "Никто"
        }
    }

    /// Из значения настройки, как ПК `audienceOf`: строка как есть, старое «да / нет» — все / никто,
    /// остальное — все.
    static func of(_ value: SettingValue?) -> Audience {
        switch value {
        case let .bool(on)?: on ? .everyone : .nobody
        case let .string(raw)?: Audience(rawValue: raw) ?? .everyone
        default: .everyone
        }
    }

    /// Видит ли смотрящий (ПК `canSee`): «Все» — любой, «Друзья» — только друг.
    func visible(toFriend isFriend: Bool) -> Bool {
        self == .everyone || (self == .friends && isFriend)
    }
}

/// Кто может отправить заявку в друзья.
enum FriendRequests: String, CaseIterable, Sendable, Identifiable {
    case everyone, fof, nobody

    var id: String { rawValue }

    var title: String {
        switch self {
        case .everyone: "Все"
        case .fof: "Друзья друзей"
        case .nobody: "Никто"
        }
    }

    static func of(_ value: SettingValue?) -> FriendRequests {
        if case let .string(raw)? = value { return FriendRequests(rawValue: raw) ?? .everyone }
        return .everyone
    }

    /// Можно ли позвать в друзья (ПК `canRequestFriend`): «Друзья друзей» — только при общих друзьях.
    func allows(hasMutualFriends: Bool) -> Bool {
        self == .everyone || (self == .fof && hasMutualFriends)
    }
}

/// Плейлисты, скрытые ото всех (`privacy.hidden_playlists`): на ПК массив id, у телефона — тот же JSON строкой
/// (`SettingValue` массивов не хранит). Сервер прячет их в публичном профиле, витрине и счётчиках
/// (`server/sonar/public_profile.py` `hidden_playlists`). Не путать с `hidden` самого плейлиста («Скрыть из «Все»»).
/// Менять в обоих местах: ПК — `app/PlaylistMenu.svelte` `togglePrivate`; Android — `android/app/src/main/java/com/folzy/sonar/core/account/Privacy.kt` `HiddenPlaylists`.
/// Чистые функции без изоляции; `@MainActor` только у `isHidden` и `toggle` (они ходят в `SettingsStore`).
enum HiddenPlaylists {
    static let key = "privacy.hidden_playlists"

    /// Массив с ПК или строка с телефона → список id; не строки и повторы отбрасываются, порядок сохраняется.
    static func parse(_ json: JSONValue?) -> [String] {
        switch json {
        case let .array(items)?:
            return unique(items.compactMap { $0.string })
        case let .string(raw)?:
            return decode(raw)
        default:
            return []
        }
    }

    /// Разбор строки с JSON-массивом. Мусор — пустой список.
    static func decode(_ raw: String) -> [String] {
        guard let data = raw.data(using: .utf8), let json = try? JSONValue(data: data), json.array != nil else { return [] }
        return parse(json)
    }

    /// Массив для синка — тот же вид, что пишет ПК.
    static func json(_ ids: [String]) -> JSONValue {
        .array(ids.map { JSONValue.string($0) })
    }

    /// Строка для `SettingValue.string` на телефоне.
    static func encode(_ ids: [String]) -> String {
        guard let data = try? JSONEncoder().encode(ids) else { return "[]" }
        return String(decoding: data, as: UTF8.self)
    }

    /// Список из значения настройки.
    static func ids(_ value: SettingValue?) -> [String] {
        if case let .string(raw)? = value { return decode(raw) }
        return []
    }

    /// Переключить id: был — убрать, не было — добавить в конец. Повторов не бывает. `hidden` — скрыт ли теперь.
    static func toggled(_ ids: [String], id: String) -> (ids: [String], hidden: Bool) {
        let list = unique(ids)
        if list.contains(id) { return (list.filter { $0 != id }, false) }
        return (list + [id], true)
    }

    private static func unique(_ ids: [String]) -> [String] {
        var seen = Set<String>()
        return ids.filter { seen.insert($0).inserted }
    }

    /// Скрыт ли плейлист от других.
    @MainActor
    static func isHidden(_ id: String, in settings: SettingsStore = .shared) -> Bool {
        ids(settings.value(key)).contains(id)
    }

    /// Переключить плейлист в настройках (дальше — обычный синк). Возвращает, скрыт ли он теперь.
    @MainActor
    @discardableResult
    static func toggle(_ id: String, in settings: SettingsStore = .shared) -> Bool {
        let next = toggled(ids(settings.value(key)), id: id)
        settings.set(key, .string(encode(next.ids)))
        return next.hidden
    }
}

/// Ключи и строки экрана «Приватность» — порядок как на ПК.
enum PrivacyKey {
    static let friendRequests = "privacy.friend_requests"
    /// «Помогать улучшать Sonar Mix и сведение» (RELEASE_1.0 §Д, `Core/Telemetry/`): раз в сутки обезличенная сводка
    /// на сервер. Умолчание — вкл; едет синком, как остальные `privacy.*`. В `all` не входит: выход из аккаунта его не стирает
    /// (без входа сводка и так не копится).
    static let improveMix = "privacy.improve_mix"

    /// Все ключи, которые телефон хранит и синхронизирует (при выходе из аккаунта стираются — `AccountStore.signedOut`).
    static var all: Set<String> {
        Set([friendRequests] + (rows + presence + social).map(\.key))
    }

    struct Row: Identifiable, Sendable {
        let key: String
        /// Ключи перевода.
        let title: String
        let hint: String
        /// Только «Друзья» и «Никто» (личные сообщения — только между друзьями, антиспам).
        var friendsOnly = false
        var id: String { key }

        var audiences: [Audience] { friendsOnly ? [.friends, .nobody] : Audience.allCases }
    }

    static let rows: [Row] = [
        Row(key: "privacy.playlists", title: "Плейлисты", hint: "Все плейлисты разом"),
        Row(key: "privacy.likes", title: "Любимые", hint: "Треки с лайком"),
        Row(key: "privacy.now_playing", title: "Что играет сейчас", hint: "Трек, который звучит сейчас, а на паузе — последний"),
        Row(key: "privacy.stats", title: "Статистика", hint: "Прослушивания, часы и любимые артисты"),
        Row(key: "privacy.friends", title: "Друзья", hint: "Список друзей и сколько их"),
    ]

    /// Что видят друзья в «Сейчас слушают друзья» (по умолчанию «Друзья», как на ПК).
    static let presence: [Row] = [
        // видят только друзья (`/friends/now`), поэтому «Все» = «Друзья» — его нет
        Row(key: "privacy.online", title: "В сети", hint: "Онлайн ли я и когда был в Sonar", friendsOnly: true),
        Row(key: "privacy.device", title: "Устройство", hint: "С компьютера или телефона играю", friendsOnly: true),
        Row(key: "privacy.queue_add", title: "Кто может кинуть трек в очередь", hint: "В комнате и из сообщений", friendsOnly: true),
    ]

    /// Комнаты и сообщения — по умолчанию «Друзья», порядок как на ПК.
    static let social: [Row] = [
        Row(key: "privacy.messages", title: "Кто может писать мне", hint: "Личные сообщения и треки от других", friendsOnly: true),
        Row(key: "privacy.room_invites", title: "Кто может звать в комнату", hint: "Приглашения слушать вместе"),
        Row(key: "privacy.room_visible", title: "Кто видит мою комнату", hint: "Можно зайти без приглашения"),
    ]
}
