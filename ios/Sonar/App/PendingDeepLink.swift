import Foundation

/// В памяти остаётся только последнее намерение. До входа у ссылки нет
/// владельца, поэтому первый вошедший подтверждает её вручную.
struct PendingDeepLink: Identifiable {
    struct State: Equatable {
        let user: String?
        let stamp: AccountStore.SessionStamp
        let checkingServer: Bool
        let needsLogin: Bool
        let permitted: Bool
        let checkingAccess: Bool
        let offlineRevision: UInt64
        let intent: Int
    }

    enum Action: Equatable {
        case wait
        case confirm
        case open(URL)
        case discard
    }

    let id = UUID()
    let url: URL
    private let initial: State
    private var confirmedOwner: String?
    private var consumed = false

    init(url: URL, state: State) {
        self.url = url
        initial = state
    }

    mutating func resolve(_ now: State, confirming: UUID? = nil) -> Action {
        guard !consumed else { return .discard }
        let result = decide(now, confirming: confirming)
        if result != .wait && result != .confirm { consumed = true }
        return result
    }

    private mutating func decide(_ now: State, confirming: UUID?) -> Action {
        guard now.stamp.base == initial.stamp.base, now.stamp.enabled == initial.stamp.enabled,
              now.stamp.serverRevision == initial.stamp.serverRevision,
              now.intent == initial.intent, now.offlineRevision == initial.offlineRevision else { return .discard }
        if let owner = initial.user {
            guard now.user == owner, now.stamp == initial.stamp else { return .discard }
        } else if let owner = now.user {
            guard now.stamp.epoch == initial.stamp.epoch &+ 1,
                  confirmedOwner == nil || confirmedOwner == owner else { return .discard }
            let arriving = confirmedOwner == nil
            confirmedOwner = owner
            // В тот же цикл RootView начинает проверку допуска новой сессии.
            // Предыдущий отказ гостю ещё не ответ для вошедшего.
            if arriving && !now.permitted { return .wait }
        } else {
            guard now.stamp == initial.stamp, confirmedOwner == nil else { return .discard }
            if now.checkingServer || now.needsLogin { return .wait }
        }
        guard now.permitted else { return now.checkingAccess ? .wait : .discard }
        if confirmedOwner != nil && confirming != id { return .confirm }
        return .open(url)
    }
}
