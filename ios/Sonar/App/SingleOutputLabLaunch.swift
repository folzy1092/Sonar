import Foundation

/// One-shot, process-local admission for a Dev experiment. Never run two output graphs.
/// The switch is consumed before any standard app state is constructed; normal mode is restored on the next launch.
@MainActor
enum SingleOutputLabLaunch {
    static let requestKey = "diag.singleOutputNextLaunch"
    private(set) static var active = false
    private static var ordinaryIntentAdmitted = false
    private static var booted = false
    static var stopTransport: (@MainActor () -> Void)?

    static func consumeOnLaunch(defaults: UserDefaults = .standard) -> Bool {
        guard !booted else { return active }
        booted = true
        let requested = defaults.bool(forKey: requestKey)
        defaults.removeObject(forKey: requestKey)
        active = requested && !ordinaryIntentAdmitted && AccountStore.shared.signedIn && SonarDeep.amDev
        return active
    }

    /// Intent may arrive before the first scene; never switch that process to the laboratory later.
    static func admitOrdinaryIntent() -> Bool {
        guard !active else { return false }
        ordinaryIntentAdmitted = true
        return true
    }

    /// Build-access revocation and explicit Pause still stop the diagnostic transport; no normal engine initialization.
    @discardableResult
    static func stopIfActive() -> Bool {
        guard active else { return false }
        stopTransport?()
        return true
    }
}
