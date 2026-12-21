/// Только владелец запроса может установить следующий трек или освободить его место.
struct PlaybackPreloadLease {
    private(set) var generation: UInt64 = 0
    private var target: (position: Int, ref: String)?
    var isActive: Bool { target != nil }

    mutating func begin(position: Int, ref: String) -> UInt64 {
        generation &+= 1
        target = (position, ref)
        return generation
    }

    mutating func invalidate() {
        generation &+= 1
        target = nil
    }

    mutating func invalidateUnless(_ matches: (Int, String) -> Bool) {
        if let target, !matches(target.position, target.ref) { invalidate() }
    }

    func owns(_ token: UInt64) -> Bool { isActive && token == generation }

    mutating func finish(_ token: UInt64) {
        if owns(token) { target = nil }
    }
}
