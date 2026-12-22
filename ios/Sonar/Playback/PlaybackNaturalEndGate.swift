/// A late end is a fact about the old item, not permission to start another one.
struct PlaybackNaturalEndGate {
    enum Decision: Equatable { case proceed, offline, park, parkAtSeek, duplicate }
    private var parked: Int?
    private var pausedSeek: Int?

    mutating func receive(generation: Int, autoplay: Bool, interrupted: Bool, offline: Bool) -> Decision {
        if offline { return .offline }
        if !autoplay, pausedSeek == generation { return .parkAtSeek }
        if parked == generation { return .duplicate }
        if autoplay && !interrupted { return .proceed }
        parked = generation
        return .park
    }

    /// Take at most once, and only for the load that parked. Seeking or replacing the queue cancels it.
    mutating func take(_ generation: Int) -> Bool {
        let matches = parked == generation
        parked = nil
        pausedSeek = nil
        return matches
    }

    mutating func didSeek(generation: Int, autoplay: Bool) {
        parked = nil
        pausedSeek = autoplay ? nil : generation
    }
    mutating func clear() { parked = nil; pausedSeek = nil }
}
