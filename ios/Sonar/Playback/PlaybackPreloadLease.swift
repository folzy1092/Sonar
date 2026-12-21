/// One outstanding ordinary preload. A retired request may still complete,
/// but it must not insert its item or clear the next request's in-flight state.
struct PlaybackPreloadLease {
    private(set) var generation: UInt64 = 0
    private(set) var isActive = false

    mutating func begin() -> UInt64 {
        generation &+= 1
        isActive = true
        return generation
    }

    mutating func invalidate() {
        generation &+= 1
        isActive = false
    }

    func owns(_ token: UInt64) -> Bool { isActive && token == generation }

    mutating func finish(_ token: UInt64) {
        if owns(token) { isActive = false }
    }
}
