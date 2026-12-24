/// Portable hardware-independent check. Build alongside PlaybackStagedRetire.swift with swiftc.
import Foundation

@MainActor protocol BlendTimer: AnyObject { func cancel() }
@MainActor final class Ticket: BlendTimer {
    let delay: Double
    let run: @MainActor () -> Void
    var cancelled = false
    init(_ delay: Double, _ run: @escaping @MainActor () -> Void) { self.delay = delay; self.run = run }
    func cancel() { cancelled = true }
}
final class Owner {}
@main enum StagedRetireTest {
    @MainActor static func main() {
        let r = PlaybackStagedRetire<Owner>()
        var q = [Ticket](), actions = [String](), checks = 0
        func check(_ ok: Bool) { checks += 1; precondition(ok, "check \(checks)") }
        let a = Owner(), b = Owner()
        func start(_ object: Owner, _ name: String) {
            r.start(owner: object, delayPause: true, schedule: { d, f in let t = Ticket(d, f); q.append(t); return t },
                    perform: { stage, cut in actions.append(name + stage.rawValue + (cut ? "!" : "")) })
        }
        start(a,"a")
        check(actions == ["apark"] && r.owns(a) && !r.owns(b)); check(q.map(\.delay) == [0.75,2])
        q[0].run(); q[0].run(); check(actions == ["apark","apause"])
        q[1].run(); check(actions == ["apark","apause","adetach"] && !r.owns(a))
        q[0].run(); q[1].run(); r.flush(); check(actions.count == 3)
        start(b,"b"); r.flush(); check(actions.suffix(3) == ["bpark","bpause!","bdetach!"])
        let before = actions; q[2].run(); q[3].run(); check(actions == before)
        start(a,"a"); start(b,"b"); q[4].run(); q[5].run()
        check(actions.suffix(4) == ["apark","apause!","adetach!","bpark"] && r.owns(b))
        q[7].run(); q[6].run(); check(actions.suffix(2) == ["bpause","bdetach"])
        start(a,"a"); q[8].run(); r.flush(); check(actions.suffix(3) == ["apark","apause","adetach!"])
        check(q.allSatisfy(\.cancelled))
        check(!PlaybackStagedRetire<Owner>.canDelayPause(remaining:0.15,rate:1))
        check(!PlaybackStagedRetire<Owner>.canDelayPause(remaining:1.75,rate:2))
        check(PlaybackStagedRetire<Owner>.canDelayPause(remaining:1.1,rate:1))
        check(!PlaybackStagedRetire<Owner>.canDelayPause(remaining:.nan,rate:1))
        r.start(owner:a,delayPause:false,schedule:{ d,f in let t=Ticket(d,f); q.append(t); return t },
                perform:{ s,_ in actions.append(s.rawValue) })
        check(actions.suffix(2) == ["park","pause"] && q.last?.delay == 2)
        r.flush(); check(actions.last == "detach" && q.last?.cancelled == true)
        let n = q.count
        r.start(owner:a,delayPause:true,schedule:{ d,f in let t=Ticket(d,f); q.append(t); return t },
                perform:{ s,_ in if s == .park { r.flush() } })
        check(q.count == n && !r.owns(a))
        start(a,"a")
        let suspendBefore = actions
        let pausedJobs = q.suffix(2)
        r.suspendTimers()
        pausedJobs.forEach { $0.run() }
        check(actions == suspendBefore && r.owns(a))
        r.flush()
        check(actions.suffix(2) == ["apause!","adetach!"] && !r.owns(a))
        print("staged retirement: \(checks) passed (including out-of-order and cancelled callbacks)")
    }
}
