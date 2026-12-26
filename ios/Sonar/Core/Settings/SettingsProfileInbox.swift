import Foundation
import Observation

@MainActor
@Observable
final class SettingsProfileInbox {
    struct Owner: Equatable {
        let userID: String?
        let base: URL?
        let epoch: Int
    }

    struct Intent: Equatable {
        fileprivate let id = UUID()
        fileprivate let owner: Owner
    }

    struct Review: Identifiable {
        var id: UUID { intent.id }
        let profile: SettingsProfile
        let intent: Intent
    }

    static let shared = SettingsProfileInbox {
        let account = AccountStore.shared
        return Owner(userID: account.user?.id, base: account.apiBaseURL, epoch: account.buildAccessSessionEpoch)
    }
    private let currentOwner: @MainActor () -> Owner
    private var active: Intent?
    var review: Review?

    init(currentOwner: @escaping @MainActor () -> Owner) {
        self.currentOwner = currentOwner
    }

    var owner: Owner { currentOwner() }
    func begin() -> Intent {
        review = nil
        let next = Intent(owner: owner)
        active = next
        return next
    }

    func current(_ intent: Intent) -> Bool { active == intent && intent.owner == owner }

    func clearIfStale() {
        if let active, !current(active) {
            self.active = nil
            review = nil
        }
    }

    /// Only the settings route is consumed here; other Sonar intents keep their own routing.
    func handle(_ url: URL, router: Router) -> Bool {
        if url.isFileURL, url.pathExtension.lowercased() == SettingsProfile.fileExtension {
            read(url, for: begin(), router: router)
            return true
        }
        guard url.scheme?.lowercased() == "sonar", url.host()?.lowercased() == "settings" else { return false }
        let intent = begin()
        if let profile = SettingsProfile(appURL: url) {
            review = Review(profile: profile, intent: intent)
        } else {
            router.say(t("Профиль повреждён или предназначен для другой платформы"))
        }
        return true
    }

    /// The ticket belongs to the tap that opened Files, not to the subsequent dismissal.
    @discardableResult
    func read(_ url: URL, for intent: Intent, router: Router) -> Task<Void, Never>? {
        guard current(intent) else { return nil }
        return Task {
            guard !Task.isCancelled, current(intent) else { return }
            let profile = await Task.detached(priority: .userInitiated) {
                try? SettingsProfile.readLocal(from: url)
            }.value
            guard !Task.isCancelled, current(intent) else { return }
            if let profile {
                review = Review(profile: profile, intent: intent)
            } else {
                router.say(t("Профиль повреждён или предназначен для другой платформы"))
            }
        }
    }

    func apply(_ request: Review, to settings: SettingsStore) -> Bool {
        guard review?.id == request.id, current(request.intent) else { return false }
        review = nil
        active = nil
        if let local = request.profile.local {
            if SonarDeep.locked(SonarDeep.mine()) {
                if local["audio.blend"] == .bool(true) { return false }
                if case let .int(space) = local["audio.space"], space >= SonarDeep.deepSpaceFrom { return false }
            }
        }
        guard settings.apply(request.profile) else { return false }
        if request.profile.local != nil { PlaybackEngine.shared.refreshProfileMode() }
        if let raw = request.profile.values[.mode] { PlaybackEngine.shared.setWaveMode(WaveMode.stored(raw)) }
        return true
    }
}
