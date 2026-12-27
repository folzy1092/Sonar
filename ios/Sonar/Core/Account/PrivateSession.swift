import Observation

/// Только в памяти этого процесса. Оба переключения и смена владельца
/// отменяют старые разрешения, даже если режим уже снова выключен.
@MainActor
@Observable
final class PrivateSession {
    static let shared = PrivateSession()
    private(set) var active = false
    private var generation: UInt64 = 0

    var mark: UInt64? { active ? nil : generation }

    func publicSince(_ start: UInt64?) -> Bool {
        start != nil && start == mark
    }

    @discardableResult
    func set(_ value: Bool) -> Bool {
        guard value != active else { return false }
        active = value
        generation &+= 1
        return true
    }

    func reset() {
        active = false
        generation &+= 1
    }
}
