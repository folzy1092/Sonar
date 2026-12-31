import Foundation
import Observation

// Места в Sonar Deep на iPhone (решение владельца 2026-12-06): место отдают только другу, список «Пригласить в подписку» —
// друзья без Deep (сервер кладёт его в `seats.candidates`). Зеркало ПК `pages/settings/DeepStatus.svelte` +
// `deep-seats.ts`, **правила менять в обоих местах**. Запросы — `APIClient` с сессией аккаунта (API.md «Оплата и Sonar Deep»).

/// Человек в подписке: владелец, занятое место или кандидат на место.
struct DeepSeatMember: Decodable, Hashable, Sendable, Identifiable {
    var username: String
    var displayName: String
    var avatarURL: String?
    /// Только у занятых мест: `false` — тариф сейчас даёт меньше мест, это место не действует.
    var active: Bool?
    var id: String { username }

    enum CodingKeys: String, CodingKey {
        case username, active
        case displayName = "display_name"
        case avatarURL = "avatar_url"
    }

    init(username: String, displayName: String = "", avatarURL: String? = nil, active: Bool? = nil) {
        self.username = username
        self.displayName = displayName
        self.avatarURL = avatarURL
        self.active = active
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        username = try c.decode(String.self, forKey: .username)
        displayName = try c.decodeIfPresent(String.self, forKey: .displayName) ?? ""
        avatarURL = try c.decodeIfPresent(String.self, forKey: .avatarURL)
        active = try c.decodeIfPresent(Bool.self, forKey: .active)
    }

    /// Для `FriendAvatar`.
    var friend: FriendMember { FriendMember(username: username, displayName: displayName, avatarURL: avatarURL) }
}

/// Места подписки — только у владельца своей подписки.
struct DeepSeats: Decodable, Sendable {
    var total: Int
    var members: [DeepSeatMember]
    /// Нет поля (старый сервер) — пусто.
    var candidates: [DeepSeatMember]?

    var free: Int { total - members.count }
}

/// Ответ `GET /me/subscription` и действий с местами (`POST` / `DELETE /me/subscription/seats…`).
struct DeepSubscriptionState: Decodable, Sendable {
    var deep: Bool
    var plan: String?
    /// Конец срока, мс Unix.
    var endsAt: Int64?
    /// `own` — своя подписка, `seat` — место в чужой.
    var via: String?
    var owner: DeepSeatMember?
    var seats: DeepSeats?
    // Informational live schedule; optional for legacy servers, never entitlement.
    var planEndsAt: Int64? = nil
    var subscriptionEndsAt: Int64? = nil
    var nextPlan: String? = nil
    var nextPlanStartsAt: Int64? = nil

    enum CodingKeys: String, CodingKey {
        case deep, plan, via, owner, seats
        case endsAt = "ends_at"
        case planEndsAt = "plan_ends_at"
        case subscriptionEndsAt = "subscription_ends_at"
        case nextPlan = "next_plan"
        case nextPlanStartsAt = "next_plan_starts_at"
    }

    var isSeat: Bool { via == "seat" && owner != nil }
}

enum DeepSeatsCore {
    struct Timeline: Equatable, Sendable {
        var planEndsAt: Int64? = nil
        var totalEndsAt: Int64? = nil
        var nextPlan: String? = nil
        var nextStartsAt: Int64? = nil
    }

    /// The legacy end is total coverage, never proof of the current tier expiry.
    static func timeline(_ state: DeepSubscriptionState) -> Timeline {
        func valid(_ value: Int64?) -> Int64? {
            guard let value, value > 0, value <= 253_402_300_799_999 else { return nil }
            return value
        }
        guard state.deep else { return Timeline() }
        let legacy = valid(state.endsAt)
        let total = valid(state.subscriptionEndsAt).flatMap { date in
            if let legacy, date > legacy { return nil }
            return date
        } ?? legacy
        let current: Int64? = valid(state.planEndsAt).flatMap { date in
            if let total, date > total { return nil }
            return date
        }
        if state.via == "seat" { return Timeline(planEndsAt: current, totalEndsAt: current) }
        let nextStart = valid(state.nextPlanStartsAt)
        if state.via == "own", let plan = state.nextPlan, plan != state.plan,
           SonarDeep.plans.contains(where: { $0.id == plan }),
           let current, let total, total > current, nextStart == current {
            return Timeline(planEndsAt: current, totalEndsAt: total, nextPlan: plan, nextStartsAt: current)
        }
        return Timeline(planEndsAt: current, totalEndsAt: total)
    }

    /// Что написать, когда отдавать некому: нет друзей, у всех друзей уже есть Deep или мы не знаем (список друзей не загрузился).
    enum Empty: Equatable, Sendable {
        case noFriends, allDeep, unknown
    }

    /// Как ПК `candidatesOf`: кандидаты из ответа сервера; нет поля (старый сервер) — пустой список.
    static func candidates(_ seats: DeepSeats?) -> [DeepSeatMember] {
        seats?.candidates ?? []
    }

    /// Как ПК `seatsEmpty`: `friendsCount` — сколько друзей у пользователя в клиенте, `nil`, пока список не загрузился.
    static func emptyNote(friendsCount: Int?) -> Empty {
        guard let friendsCount else { return .unknown }
        return friendsCount == 0 ? .noFriends : .allDeep
    }
}

/// Состояние мест и запросы. Без входа или в офлайне — тихо пусто.
@MainActor
@Observable
final class DeepSeatsStore {
    static let shared = DeepSeatsStore()

    private var response: DeepSubscriptionState?
    private var responseStamp: AccountStore.SessionStamp?
    var info: DeepSubscriptionState? {
        !OfflineFlag.isOn && responseStamp == AccountStore.shared.sessionStamp ? response : nil
    }
    private(set) var busy = false

    private var client: APIClient? {
        guard !OfflineFlag.isOn, let base = AccountStore.shared.apiBaseURL, let token = AccountStore.shared.sessionToken else { return nil }
        return APIClient(base: base, token: token)
    }

    private struct SeatBody: Encodable { var username: String }

    /// Подписка с сервера. Сервер молчит — карточку не показываем, тарифы на экране работают и так (как ПК).
    func load() async {
        let stamp = AccountStore.shared.sessionStamp
        guard let client else { response = nil; responseStamp = nil; return }
        let data = try? await client.send("GET", "me/subscription", as: DeepSubscriptionState.self)
        guard !Task.isCancelled, !OfflineFlag.isOn, stamp == AccountStore.shared.sessionStamp else { return }
        responseStamp = stamp
        response = data
    }

    /// Отдать место другу. `403 not_friends` и остальные ошибки — с текстом сервера.
    func give(_ username: String) async throws {
        try await act { client in
            try await client.send("POST", "me/subscription/seats", body: SeatBody(username: FriendsCore.cleanNick(username)),
                                  as: DeepSubscriptionState.self)
        }
    }

    /// Владелец забирает место.
    func take(_ username: String) async throws {
        try await act { client in
            try await client.send("DELETE", "me/subscription/seats/\(FriendsCore.pathNick(username))", as: DeepSubscriptionState.self)
        }
    }

    /// Уйти с чужого места: тот же запрос со своим ником.
    func leave() async throws {
        guard let me = AccountStore.shared.user?.username, !me.isEmpty else {
            throw APIError(status: 0, code: "signed_out", message: t("Войди в аккаунт Sonar"))
        }
        try await take(me)
    }

    /// Действие: сервер отвечает новым состоянием; `/me` перечитываем — замки Deep пересчитаются.
    private func act(_ run: (APIClient) async throws -> DeepSubscriptionState) async throws {
        guard !busy else { return }
        if OfflineFlag.isOn { throw APIError(status: 0, code: "offline", message: t("Нет доступа к сети: включён офлайн-режим")) }
        guard let client else { throw APIError(status: 0, code: "signed_out", message: t("Войди в аккаунт Sonar")) }
        let stamp = AccountStore.shared.sessionStamp
        busy = true
        defer { busy = false }
        let data = try await run(client)
        guard !Task.isCancelled, !OfflineFlag.isOn, stamp == AccountStore.shared.sessionStamp else { throw CancellationError() }
        responseStamp = stamp
        response = data
        try? await AccountStore.shared.refreshMe()
        guard !Task.isCancelled, stamp == AccountStore.shared.sessionStamp else { throw CancellationError() }
    }
}
