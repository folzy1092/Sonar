// Stand-ins for account/entitlement only. The admission policy under test is the actual app entry.
// Run a fresh process for every input: SingleOutputLabLaunch intentionally has process lifetime.
import Foundation

@MainActor final class AccountStore {
    static let shared = AccountStore()
    var signedIn = false
}
@MainActor enum SonarDeep { static var amDev = false }

@main @MainActor
enum OutputRewriteLaunchChecks {
    static func main() {
        let flags = CommandLine.arguments.dropFirst().map { $0 == "1" }
        precondition(flags.count == 4)
        let (request, signed, dev, early) = (flags[0], flags[1], flags[2], flags[3])
        let suite = "sonar-rewrite-regression-" + UUID().uuidString
        let defaults = UserDefaults(suiteName: suite)!
        defer { defaults.removePersistentDomain(forName: suite) }
        AccountStore.shared.signedIn = signed
        SonarDeep.amDev = dev
        defaults.set(request, forKey: SingleOutputLabLaunch.requestKey)
        if early { precondition(SingleOutputLabLaunch.admitOrdinaryIntent()) }
        let expected = signed && dev && request && !early
        precondition(SingleOutputLabLaunch.consumeOnLaunch(defaults: defaults) == expected)
        precondition(defaults.object(forKey: SingleOutputLabLaunch.requestKey) == nil)
        var stops = 0
        SingleOutputLabLaunch.stopTransport = { stops += 1 }
        precondition(SingleOutputLabLaunch.stopIfActive() == expected && stops == (expected ? 1 : 0))
        precondition(SingleOutputLabLaunch.admitOrdinaryIntent() == !expected)
        defaults.set(!request, forKey: SingleOutputLabLaunch.requestKey)
        // A second Scene registration must never switch output engines mid-session.
        precondition(SingleOutputLabLaunch.consumeOnLaunch(defaults: defaults) == expected)
    }
}
