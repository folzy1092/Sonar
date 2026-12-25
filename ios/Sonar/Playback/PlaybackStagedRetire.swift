/// Isolated device comparison of the *old* local deck's native teardown. Stages are timed
/// independently, so a late callback cannot extend detention by another full interval.
/// Reuse/seek/route changes drain synchronously and invalidate every outstanding callback.
@MainActor
final class PlaybackStagedRetire<Owner: AnyObject> {
    enum Stage: String { case park, pause, detach }
    typealias Schedule = (Double, @escaping @MainActor () -> Void) -> BlendTimer
    private var revision: UInt = 0
    private var owner: Owner?
    private var paused = false
    private var timersSuspended = false
    private var perform: ((Stage, Bool) -> Void)?
    private var timers: [BlendTimer] = []

    var hasOwner: Bool { owner != nil }

    func owns(_ candidate: Owner) -> Bool { owner === candidate }

    // Do not let a near-end item auto-advance its AVQueuePlayer while parked.
    // Unknown/negative/wild rates get the conservative path: pause now, detach later.
    static func canDelayPause(remaining: Double, rate: Double) -> Bool {
        remaining.isFinite && rate.isFinite && rate > 0 && remaining / rate > 1.0
    }

    func start(owner: Owner, delayPause: Bool, schedule: Schedule, perform: @escaping (Stage, Bool) -> Void) {
        flush()
        revision &+= 1
        let lease = revision
        self.owner = owner
        self.perform = perform
        paused = false
        timersSuspended = false
        perform(.park, false)
        guard revision == lease else { return }
        if delayPause {
            timers.append(schedule(0.75) { [weak self] in self?.pause(lease, cut: false) })
        } else {
            pause(lease, cut: false)
        }
        guard revision == lease else { return }
        timers.append(schedule(2.0) { [weak self] in self?.finish(lease, cut: false) })
    }

    private func pause(_ lease: UInt, cut: Bool) {
        guard owner != nil, revision == lease, !paused, cut || !timersSuspended else { return }
        paused = true
        perform?(.pause, cut)
    }

    private func finish(_ lease: UInt, cut: Bool) {
        guard owner != nil, revision == lease, cut || !timersSuspended else { return }
        pause(lease, cut: cut)
        guard owner != nil, revision == lease else { return }
        let act = perform
        revision &+= 1
        timers.forEach { $0.cancel() }; timers.removeAll()
        owner = nil; perform = nil
        act?(.detach, cut)
    }

    /// Media services are gone; do not make scheduled native audio calls during invalidation.
    /// Keep the inert lease so reset or the next explicit transport action can drain it.
    func suspendTimers() {
        timersSuspended = true
        timers.forEach { $0.cancel() }; timers.removeAll()
    }

    func flush() { finish(revision, cut: true) }
}
