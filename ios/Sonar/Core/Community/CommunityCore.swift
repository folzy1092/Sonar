import Foundation

// «Сообщество» (COMMUNITY Э3/Э6): разбор ответов `/api/community/*` и правила таблицы «Слушатели» — порт ПК
// `windows/src/lib/community.ts`. Правила менять в обоих местах (тесты `CommunityCoreTests` и `community.test.ts`).

enum CommunityPeriod: String, CaseIterable, Sendable {
    case week, month, all
    /// Ключ перевода (тот же, что на ПК).
    var title: String {
        switch self {
        case .week: "Неделя"
        case .month: "Месяц"
        case .all: "Всё время"
        }
    }
}

enum CommunityScope: String, CaseIterable, Sendable {
    case friends, all
    var title: String { self == .friends ? "Друзья" : "Весь Sonar" }
}

struct ListenerUser: Hashable, Sendable {
    var username: String
    var displayName: String
    var avatarURL: String?
    var deep: Bool
}

struct ListenerRow: Hashable, Sendable, Identifiable {
    var pos: Int
    var user: ListenerUser
    var hours: Double
    var plays: Int
    var id: String { user.username }
}

struct ListenerMe: Hashable, Sendable {
    var pos: Int
    var hours: Double
    var plays: Int
}

struct Listeners: Hashable, Sendable {
    var period: CommunityPeriod
    var scope: CommunityScope
    var updatedAt: Int
    var items: [ListenerRow]
    var me: ListenerMe?
}

struct SharedPlaylistCard: Hashable, Sendable, Identifiable {
    var code: String
    var album: Bool
    var title: String
    var owner: ListenerUser?
    var trackCount: Int
    var covers: [String]
    var opens: Int
    var saves: Int
    var id: String { code }
}

enum CommunityCore {
    static let top = 10
    static let topMore = 50

    private static func str(_ v: Any?) -> String { v as? String ?? "" }
    /// Число из JSON, как `num` ПК: не число (и `true`/`false`) — `fallback`. `is Bool` не годится — на Darwin
    /// `NSNumber(1) is Bool` тоже true, поэтому логическое значение узнаём по типу CF.
    private static func num(_ v: Any?, _ fallback: Double = 0) -> Double {
        guard let n = v as? NSNumber, CFGetTypeID(n) != CFBooleanGetTypeID(), n.doubleValue.isFinite else { return fallback }
        return n.doubleValue
    }

    /// Целое из JSON; огромное (`1e300`) не роняет приложение, а упирается в край.
    private static func int(_ v: Any?, _ fallback: Int = 0) -> Int {
        let d = num(v, Double(fallback)).rounded(.towardZero)
        return Int(exactly: d) ?? (d > 0 ? Int.max : Int.min)
    }

    private static func flag(_ v: Any?) -> Bool {
        guard let n = v as? NSNumber, CFGetTypeID(n) == CFBooleanGetTypeID() else { return false }
        return n.boolValue
    }

    static func user(_ v: Any?) -> ListenerUser? {
        guard let o = v as? [String: Any] else { return nil }
        let name = str(o["username"])
        guard !name.isEmpty else { return nil }
        let display = str(o["display_name"])
        let avatar = str(o["avatar_url"])
        return ListenerUser(username: name, displayName: display.isEmpty ? name : display,
                            avatarURL: avatar.isEmpty ? nil : avatar, deep: flag(o["deep"]))
    }

    /// Ответ `GET /community/listeners` (JSON) → строки; мусорные строки отбрасываются, места — как прислал сервер.
    static func parseListeners(_ data: Data) -> Listeners? {
        guard let r = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else { return nil }
        var items: [ListenerRow] = []
        for case let o as [String: Any] in (r["items"] as? [Any] ?? []) {
            guard let u = user(o["user"]) else { continue }
            items.append(ListenerRow(pos: int(o["pos"], items.count + 1), user: u, hours: num(o["hours"]), plays: int(o["plays"])))
        }
        var me: ListenerMe?
        if let m = r["me"] as? [String: Any] {
            me = ListenerMe(pos: int(m["pos"]), hours: num(m["hours"]), plays: int(m["plays"]))
        }
        return Listeners(period: CommunityPeriod(rawValue: str(r["period"])) ?? .week,
                         scope: CommunityScope(rawValue: str(r["scope"])) ?? .all,
                         updatedAt: int(r["updated_at"]), items: items, me: me)
    }

    /// Ответ `GET /community/playlists` → карточки (без кода — мимо, обложек не больше четырёх).
    static func parsePlaylists(_ data: Data) -> [SharedPlaylistCard] {
        guard let r = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else { return [] }
        var out: [SharedPlaylistCard] = []
        for case let o as [String: Any] in (r["items"] as? [Any] ?? []) {
            let code = str(o["code"])
            guard !code.isEmpty else { continue }
            let title = str(o["title"])
            out.append(SharedPlaylistCard(code: code, album: str(o["kind"]) == "album", title: title.isEmpty ? code : title,
                                          owner: user(o["owner"]), trackCount: int(o["track_count"]),
                                          covers: Array((o["covers"] as? [Any] ?? []).compactMap { $0 as? String }.prefix(4)),
                                          opens: int(o["opens"]), saves: int(o["saves"])))
        }
        return out
    }

    /// Своя строка внизу: я есть за период, а среди видимых строк меня нет.
    static func ownFooter(_ l: Listeners, me: String, shown: Int) -> ListenerMe? {
        guard let mine = l.me else { return nil }
        return l.items.prefix(shown).contains { $0.user.username == me } ? nil : mine
    }

    /// Доля полосы строки: часы относительно лидера.
    static func share(_ hours: Double, top: Double) -> Double {
        top > 0 ? min(1, max(0, hours / top)) : 0
    }

    /// Ширина полосы доли: доля × доступная ширина, но не уже двух радиусов (= толщины, у капсулы радиус — половина
    /// толщины), чтобы у малой доли полоса оставалась скруглённой, а не обрубком; и не шире доступного.
    /// Менять в обоих местах: ПК `.lrow::after` (min-width), Android `CommunityCore.barWidth`.
    nonisolated static func barWidth(share: Double, available: Double, thickness: Double) -> Double {
        let room = max(0, available)
        return min(room, max(thickness, room * share))
    }

    /// Часы: «12,5» до сотни с одной цифрой после запятой, дальше — целые; меньше 0,1 — «< 0,1».
    static func hoursLabel(_ hours: Double, locale: Locale) -> String {
        let f = NumberFormatter()
        f.locale = locale
        f.numberStyle = .decimal // разделитель тысяч, как `toLocaleString` ПК: «1 234»
        f.minimumFractionDigits = 0
        f.maximumFractionDigits = hours < 100 ? 1 : 0
        if hours > 0 && hours < 0.1 { return "< " + (f.string(from: 0.1) ?? "0.1") }
        return f.string(from: NSNumber(value: hours)) ?? "\(hours)"
    }
}
