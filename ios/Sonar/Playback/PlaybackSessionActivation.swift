/// Cache only confirmed setup. Invalidation never starts the session or the player;
/// the existing playback intent and interruption policy decide when to call prepare again.
@MainActor
final class PlaybackSessionActivation {
    enum Stage { case category, activation }
    enum Outcome { case cached, ready, invalidated, failed(Stage, any Error) }

    private(set) var interrupted = false
    private(set) var ready = false
    private var generation: UInt = 0

    func invalidate() {
        ready = false
        generation &+= 1
    }

    func beganInterruption() {
        interrupted = true
        invalidate()
    }

    func endedInterruption() { interrupted = false }

    func prepare(category: () throws -> Void, activate: () throws -> Void) -> Outcome {
        guard !interrupted else { return .invalidated }
        guard !ready else { return .cached }
        let ticket = generation
        do { try category() } catch { return .failed(.category, error) }
        guard ticket == generation else { return .invalidated }
        do { try activate() } catch { return .failed(.activation, error) }
        // A system notification can invalidate the session while a platform setter runs.
        guard ticket == generation else { return .invalidated }
        ready = true
        return .ready
    }
}
