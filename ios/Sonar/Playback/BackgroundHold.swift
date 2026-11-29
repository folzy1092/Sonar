import Foundation
#if canImport(UIKit)
import UIKit
#endif

/// То, что на самом деле открывает и закрывает задачу у системы.
@MainActor
protocol BackgroundHoldSystem: AnyObject {
    /// Открыть задачу; `expired` — система вот-вот закроет её сама.
    func begin(_ name: String, expired: @escaping @MainActor @Sendable () -> Void) -> Int
    func end(_ id: Int)
}

/// Фоновая задача на время сетевого шага плеера (IOS_COMPACT Б1): пока ссылка на следующий трек не получена,
/// звук не идёт, а фоновый режим `audio` держит процесс, только пока звук есть, — без задачи iOS замораживает Sonar
/// посреди запроса. `begin` — задача открыта, `end` — закрыта; повторный `end` безопасен, по истечении задача
/// закрывается сама. Счёт токенов — без UIKit (`BackgroundHoldSystem`), чтобы гонять XCTest.
@MainActor
final class BackgroundHold {
    struct Token: Hashable, Sendable {
        let id: Int
    }

    static let shared = BackgroundHold(system: UIKitSystem())

    private let system: BackgroundHoldSystem
    private var nextId = 0
    /// Открытые: токен → номер задачи у системы.
    private var open: [Int: Int] = [:]

    init(system: BackgroundHoldSystem) {
        self.system = system
    }

    /// Сколько задач открыто сейчас.
    var count: Int { open.count }

    func isOpen(_ token: Token) -> Bool { open[token.id] != nil }

    func begin(_ name: String) -> Token {
        nextId += 1
        let token = Token(id: nextId)
        let id = system.begin(name) { [weak self] in self?.end(token) }
        open[token.id] = id
        return token
    }

    /// Закрыть; уже закрытую (руками или по истечении) — ничего не делает.
    func end(_ token: Token) {
        guard let id = open.removeValue(forKey: token.id) else { return }
        system.end(id)
    }

    /// Закрыть, если есть, и обнулить — частый ход «держим одну задачу на шаг».
    func end(_ token: inout Token?) {
        if let held = token { end(held) }
        token = nil
    }

    #if canImport(UIKit)
    private final class UIKitSystem: BackgroundHoldSystem {
        func begin(_ name: String, expired: @escaping @MainActor @Sendable () -> Void) -> Int {
            let id = UIApplication.shared.beginBackgroundTask(withName: name) {
                MainActor.assumeIsolated { expired() }
            }
            return id.rawValue
        }

        func end(_ id: Int) {
            let task = UIBackgroundTaskIdentifier(rawValue: id)
            guard task != .invalid else { return }
            UIApplication.shared.endBackgroundTask(task)
        }
    }
    #else
    private final class UIKitSystem: BackgroundHoldSystem {
        func begin(_ name: String, expired: @escaping @MainActor @Sendable () -> Void) -> Int { 0 }
        func end(_ id: Int) {}
    }
    #endif
}
