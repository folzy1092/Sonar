/// A→B→A маяк: старый запрос A не считается новым, даже если итоговые настройки равны.
struct WavePickRevision: Sendable {
    private var key: String?
    private(set) var value: UInt64 = 0

    @discardableResult
    mutating func observe(_ next: String) -> UInt64 {
        if key != next {
            key = next
            value &+= 1
        }
        return value
    }
}
