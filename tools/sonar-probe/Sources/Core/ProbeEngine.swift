import Foundation
import Combine

protocol ProbeRunning: AnyObject {
    var stopped: String? { get }
    func perform(_ step: ProbeStep, done: @escaping (ProbeAttempt) -> Void)
    func stop(_ reason: String)
    func close()
}
extension ProbeTransport: ProbeRunning {}

@MainActor final class ProbeEngine: ObservableObject {
    @Published private(set) var progress: [String] = []
    private let transport: ProbeRunning
    private let defaults: UserDefaults
    private let now: () -> Date
    private var running = false
    private var used = false
    private var stopReason: String?
    private var consecutiveErrors = 0
    private var skipLarge = false
    private var payloadBlocked = false
    init(transport: ProbeRunning = ProbeTransport(), defaults: UserDefaults = .standard, now: @escaping () -> Date = Date.init) {
        self.transport = transport; self.defaults = defaults; self.now = now
    }

    func stop(_ reason: String) {
        guard stopReason == nil else { return }
        stopReason = reason; transport.stop(reason)
    }
    func run(onAttempt: @escaping @MainActor (ProbeAttempt) -> Void) async -> String {
        if let stopReason { return stopReason }
        guard !used else { return "cancelled" }
        running = true; used = true
        let deadline = DispatchWorkItem { [weak self] in self?.stop("timeBudget") }
        DispatchQueue.main.asyncAfter(deadline: .now() + 120, execute: deadline)
        defer { running = false; deadline.cancel(); transport.close() }
        for steps in ProbePlan.groups {
            if Task.isCancelled { stop("cancelled") }
            if stopReason != nil || transport.stopped != nil { break }
            // Start both members on the same main-queue turn, without waiting for DNS or one another.
            await withCheckedContinuation { (wait: CheckedContinuation<Void, Never>) in
                var left = steps.count
                for step in steps {
                    let label = step.target.host + (step.target.tcp ? ":\(step.target.port)" : step.target.path)
                    progress.append(label)
                    let complete: (ProbeAttempt) -> Void = { [self] a in
                        updatePolicy(a, for: step.target)
                        onAttempt(a)
                        if let i = progress.firstIndex(of: label) { progress.remove(at: i) }
                        left -= 1
                        if left == 0 { wait.resume() }
                    }
                    if let skip = skipReason(step.target) {
                        var a = step.attempt(at: now()); a.outcome = "skipped"; a.reason = skip; complete(a)
                    } else { transport.perform(step, done: complete) }
                }
            }
        }
        return stopReason ?? transport.stopped ?? "completed"
    }

    private func skipReason(_ target: ProbeTarget) -> String? {
        guard case let .payload(kb) = target else { return nil }
        if payloadBlocked { return "serverRateLimit" }
        if skipLarge && kb >= 64 { return "twoSmallTransportFailures" }
        let time = now().timeIntervalSince1970
        if defaults.double(forKey: "payloadRetryUntil") > time { return "serverRateLimit" }
        var times = (defaults.array(forKey: "payloadTimes") as? [Double] ?? []).filter { $0 > time - 60 && $0 <= time }
        if times.count >= 80 { return "localRateLimit" }
        times.append(time); defaults.set(times, forKey: "payloadTimes")
        return nil
    }
    private func updatePolicy(_ a: ProbeAttempt, for target: ProbeTarget) {
        guard case let .payload(kb) = target, a.outcome != "skipped" else { return }
        if a.status == 429 {
            payloadBlocked = true
            let time = now().timeIntervalSince1970
            let seconds = a.retryAfter.flatMap(Double.init)
            let f = DateFormatter(); f.locale = Locale(identifier: "en_US_POSIX")
            f.timeZone = TimeZone(secondsFromGMT: 0); f.dateFormat = "EEE, dd MMM yyyy HH:mm:ss zzz"
            let until = a.retryAfter.flatMap(f.date(from:))?.timeIntervalSince1970
            defaults.set(max(time + 60, until ?? (time + (seconds ?? 60))), forKey: "payloadRetryUntil")
        }
        if kb <= 16 {
            consecutiveErrors = ["transportError","timeout"].contains(a.outcome) ? consecutiveErrors + 1 : 0
            if consecutiveErrors >= 2 { skipLarge = true }
        }
    }
}
