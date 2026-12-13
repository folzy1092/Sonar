import Foundation

// Подписка Sonar Deep (решение владельца 2026-11-18), порт ПК `lib/subscription.ts`: в приложении выбирают
// тариф и срок, оплата — на сайте `try-sonar.ru/pay` (будущая платёжка). Платно — только функции Sonar,
// не доступ к музыке. Помесячные цены утвердил владелец, скидки за срок — черновик; с сервером придут из
// `GET /config`, тогда эта таблица — запасная. Меняешь здесь — поменяй и на ПК (и наоборот).

enum SonarDeep {
    /// Название подписки (бренд, не переводится).
    static let name = "Sonar Deep"

    struct Plan: Identifiable, Equatable, Sendable {
        let id: String
        /// Бренд, не переводится.
        let name: String
        /// Сколько аккаунтов: ты и ещё N − 1.
        let seats: Int
        /// Цена за месяц при оплате помесячно, ₽.
        let monthly: Int
    }

    struct Period: Identifiable, Equatable, Sendable {
        let id: String
        let months: Int
        /// Скидка за срок, доля (0.25 = −25 %).
        let discount: Double
    }

    static let plans: [Plan] = [
        Plan(id: "ping", name: "Ping", seats: 1, monthly: 150),
        Plan(id: "echo", name: "Echo", seats: 2, monthly: 285),
        Plan(id: "pod", name: "Pod", seats: 3, monthly: 425),
        Plan(id: "fleet", name: "Fleet", seats: 4, monthly: 570),
    ]

    /// Строка под тарифами: кому достаётся Deep — «только для тебя» / «для тебя и ещё одного друга…» (как ПК
    /// `seatsNote` в `Subscription.svelte`); друзья — с аккаунтом Sonar.
    static func seatsNote(seats: Int, lang: Lang) -> String {
        let friends = seats - 1
        switch friends {
        case ...0: return I18n.translate("Deep только для тебя", lang: lang)
        case 1: return I18n.translate("Deep для тебя и ещё одного друга, у которого есть аккаунт Sonar", lang: lang)
        case 2: return I18n.translate("Deep для тебя и ещё двух друзей, у которых есть аккаунт Sonar", lang: lang)
        case 3: return I18n.translate("Deep для тебя и ещё трёх друзей, у которых есть аккаунт Sonar", lang: lang)
        default:
            let forms = ["Deep для тебя и ещё {n} друга, у которого есть аккаунт Sonar",
                         "Deep для тебя и ещё {n} друзей, у которых есть аккаунт Sonar",
                         "Deep для тебя и ещё {n} друзей, у которых есть аккаунт Sonar"]
            return I18n.fill(I18n.plural(friends, forms, lang: lang), ["n": String(friends)])
        }
    }

    static let periods: [Period] = [
        Period(id: "1m", months: 1, discount: 0),
        Period(id: "3m", months: 3, discount: 0.1),
        Period(id: "6m", months: 6, discount: 0.15),
        Period(id: "12m", months: 12, discount: 0.25),
    ]

    /// Что даёт Sonar Deep — ключи перевода (общие с ПК), по важности.
    static let perks: [String] = [
        "Объёмный звук 3D · 8D · 12D · 16D",
        "Реверб и пространство: зал, клуб, собор",
        "Эквалайзер",
        "Сведение: DJ-переходы между треками и сеты без пауз",
        "Sonar Mix под себя: тонкая подстройка, свои волны, больше настроений",
        "Подробная статистика: история без срока, итоги за любой период, экспорт",
        "Больше устройств и пульт-плюс: очередь и эквалайзер ПК с iPhone, передача трека с той же секунды",
        "Перевод текстов песен",
        "Кэш треков без лимита",
        "Плейлисты без лимита",
        "Больше умных плейлистов",
        "Перенос плейлистов из сервисов без лимита",
        "Свои темы оверлея и OBS-плашки",
        "Приоритет у баг-репортов и идей в боте",
        "Чат подписчиков",
        "Доступ к бета-версиям",
    ]

    /// Округление цены за срок — вниз до 5 ₽, но не меньше 5.
    private static let priceStep = 5

    /// Цена за весь срок, ₽: месяц — как есть, дольше — со скидкой, округлено вниз до 5 ₽ (как ПК `price`).
    static func price(_ plan: Plan, _ period: Period) -> Int {
        if period.months == 1 { return plan.monthly }
        let raw = Double(plan.monthly * period.months) * (1 - period.discount)
        return max(priceStep, Int((raw / Double(priceStep)).rounded(.down)) * priceStep)
    }

    /// Скидка в процентах от помесячной оплаты — по итоговой цене.
    static func savedPercent(_ plan: Plan, _ period: Period) -> Int {
        if period.months == 1 { return 0 }
        let full = Double(plan.monthly * period.months)
        return Int(((1 - Double(price(plan, period)) / full) * 100).rounded())
    }

    /// Ссылка на оплату: аккаунт сайт берёт из входа на сайте, а @username — подсказка, чей аккаунт оплачивается.
    static func payURL(plan: String, period: String, username: String?) -> URL? {
        var parts = URLComponents(string: "\(LocalProfile.siteURL)/pay")
        var query = [URLQueryItem(name: "plan", value: plan), URLQueryItem(name: "period", value: period)]
        let name = username.map(LocalProfile.cleanUsername) ?? ""
        if !name.isEmpty { query.append(URLQueryItem(name: "u", value: name)) }
        parts?.queryItems = query
        return parts?.url
    }

    // MARK: Статус подписки аккаунта

    /// Уровень: бесплатный, Sonar Deep (своя или место в чужой) или разработчик Sonar (всё открыто).
    enum Tier: String, Equatable, Sendable {
        case free
        case deep
        case dev
    }

    /// Подписка аккаунта (как ПК `Subscription`): открыто ли Sonar Deep, сняты ли бесплатные лимиты, до какого числа.
    struct Subscription: Equatable, Sendable {
        let tier: Tier
        /// Открыты функции Sonar Deep.
        let deep: Bool
        /// Бесплатные лимиты (плейлисты, перенос, кэш) не действуют.
        let unlimited: Bool
        /// Конец срока; nil — без срока.
        let until: Date?
        /// Тариф своей подписки или той, где у тебя место.
        var plan: String? = nil
        /// Место в чужой подписке.
        var seat: Bool = false
        /// Сервер включил оплату (`PAYMENTS_ENABLED`) — пределы и замки Deep действуют.
        var enforced: Bool = false
    }

    /// Поле `subscription` из `GET /me` (API.md §1), как ПК `ServerSubscription`.
    struct ServerSubscription: Codable, Equatable, Sendable {
        var deep: Bool
        var plan: String?
        var until: Int64?
        var via: String?
        var limits: Bool?
        /// Аккаунт разработчика (`users.dev` на сервере): статус «Dev» — только отсюда, не по нику.
        var dev: Bool?
        /// Время выдачи и подпись сервера (`SubscriptionSignature`).
        var iat: Int64?
        var sig: String?
    }

    /// Ники разработчиков Sonar (без «@», в нижнем регистре) — как ПК `DEV_USERNAMES`. Только для значка «Dev» у чужих профилей;
    /// своя подписка берёт статус с сервера (`ServerSubscription.dev`).
    static let devUsernames: Set<String> = ["folzy"]

    static let freeSubscription = Subscription(tier: .free, deep: false, unlimited: false, until: nil)
    static let devSubscription = Subscription(tier: .dev, deep: true, unlimited: true, until: nil)

    /// Ник для сравнения: без пробелов по краям, без «@» в начале, в нижнем регистре (ПК `normalizeUsername`).
    static func normalizeUsername(_ raw: String?) -> String {
        LocalProfile.cleanUsername(raw ?? "").trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
    }

    /// Подписка аккаунта — ЕДИНСТВЕННОЕ место, где она решается (порт ПК `subscriptionOf`): поле `subscription`
    /// из `GET /me` (живое после оплаты на сайте); ник разработчика (`folzy`) — «Dev» всегда. Пределы и замки
    /// включает сервер (`limits`). Чужие профили (значок «Dev») — только по нику, `server` = nil. Своя подписка приходит уже
    /// проверенной (`SonarDeep.verified`).
    /// Срок с сервера уже прошёл, а `/me` ещё не перечитан — Deep не действует (ПК `subscriptionOf(…, now)`).
    static func subscriptionOf(username: String?, server: ServerSubscription? = nil, now: Date = Date()) -> Subscription {
        let enforced = server?.limits == true
        let nick = normalizeUsername(username)
        if server?.dev == true || (server == nil && !nick.isEmpty && devUsernames.contains(nick)) {
            return Subscription(tier: .dev, deep: true, unlimited: true, until: nil, enforced: enforced)
        }
        let expired = server?.until.map { Double($0) / 1000 <= now.timeIntervalSince1970 } ?? false
        guard let server, server.deep, !expired else {
            return Subscription(tier: .free, deep: false, unlimited: false, until: nil, enforced: enforced)
        }
        let plan = server.plan.flatMap { id in plans.contains { $0.id == id } ? id : nil }
        return Subscription(tier: .deep, deep: true, unlimited: true,
                            until: server.until.map { Date(timeIntervalSince1970: Double($0) / 1000) },
                            plan: plan, seat: server.via == "seat", enforced: enforced)
    }

    /// Подпись значка подписки у большого имени в профиле (решение владельца 2026-12-06), `nil` — значка нет.
    /// Зеркало ПК `lib/profile-badges.ts` `deepBadgeText` — правила менять в обоих местах.
    /// `sub` — подписка человека, если она известна клиенту: свой профиль — `SonarDeep.minePaid()` (без ника, то есть
    /// настоящая, без статуса «Dev»); у друга её нет — только признак `deep` из публичного профиля.
    /// Своя подписка — название тарифа (Ping / Echo / Pod / Fleet); место в чужой, неизвестный тариф, друг — «Deep».
    /// «Dev» — не подписка: без настоящей подписки значка нет.
    static func deepBadgeText(_ sub: Subscription?, serverDeep: Bool = false) -> String? {
        if let sub {
            guard sub.tier == .deep else { return nil }
            if sub.seat { return "Deep" }
            return plans.first { $0.id == sub.plan }?.name ?? "Deep"
        }
        return serverDeep ? "Deep" : nil
    }

    /// Пространство с этого D — Sonar Deep (docs/DEEP.md: 3D · 8D · 12D · 16D), как ПК `DEEP_SPACE_FROM`.
    static let deepSpaceFrom = 3

    /// Функция Sonar Deep закрыта: оплата включена, а подписки нет (ПК `deepLocked`).
    static func locked(_ sub: Subscription) -> Bool { sub.enforced && !sub.deep }

    /// Пространство, которое правда звучит (ПК `gatedSpace`).
    static func gatedSpace(_ space: Int, _ sub: Subscription) -> Int {
        locked(sub) && space >= deepSpaceFrom ? 0 : space
    }

    /// Реверб звучит: открыт (ПК `gatedReverb`); закрыт — 0.
    static func gatedReverb(_ reverb: Double, _ sub: Subscription) -> Double { locked(sub) ? 0 : reverb }

    /// «1 799 ₽» — узкий неразрывный пробел между тысячами и неразрывный перед ₽, как на ПК.
    static func rub(_ amount: Int) -> String {
        let digits = String(abs(amount))
        var groups: [String] = []
        var end = digits.endIndex
        while end > digits.startIndex {
            let start = digits.index(end, offsetBy: -3, limitedBy: digits.startIndex) ?? digits.startIndex
            groups.insert(String(digits[start ..< end]), at: 0)
            end = start
        }
        return (amount < 0 ? "-" : "") + groups.joined(separator: "\u{202F}") + "\u{00A0}₽"
    }
}
