import Foundation
import Observation

/// Независимо от выбранной ленты, проверяем идентичность реально установленного приложения.
@MainActor
@Observable
final class InstalledBuildAccess {
    static let shared = InstalledBuildAccess()
    static let publicDownload = URL(string: "https://try-sonar.ru/#download")!

    struct Session: Equatable, Sendable {
        let accountID: String?
        let token: String?
        var epoch = 0
        var signedIn: Bool { accountID != nil && token != nil }
    }

    private struct Lease: Equatable {
        let session: Session
        let wallExpiry: Int64
        let deadline: ContinuousClock.Instant

        var valid: Bool { AppOpen.nowMs() < wallExpiry && ContinuousClock.now < deadline }
    }

    /// Отдельный build setting: обычный релиз без явного opt-in не зависит от новой серверной ручки.
    private let enforced: Bool
    private let build: Int?
    private let defaults: UserDefaults
    private let sessionOverride: (() -> Session)?
    private let offline: () -> Bool
    private let stopPlayback: () -> Void
    private var stoppedForDenial = false
    private let origin = URL(string: "https://try-sonar.ru")!
    private var publicAllowed: Bool
    private var lease: Lease?
    private var offlineLease: Lease?
    private(set) var checking = false
    private(set) var unreachable = false
    private var request: Task<Void, Never>?
    private var retry: Task<Void, Never>?
    private var expiry: Task<Void, Never>?
    private var generation = 0

    convenience init(bundle: Bundle = .main, defaults: UserDefaults = .standard) {
        let installed = (bundle.object(forInfoDictionaryKey: "CFBundleVersion") as? String).flatMap(Int.init)
        self.init(enforced: bundle.object(forInfoDictionaryKey: "SonarEnforceBuildAccess") as? String == "1",
                  build: installed, defaults: defaults, offline: { OfflineFlag.isOn },
                  stopPlayback: {
                      if !SingleOutputLabLaunch.stopIfActive() { PlaybackEngine.shared.suspendForBuildAccess() }
                  })
    }

    init(enforced: Bool, build: Int?, defaults: UserDefaults, session: (() -> Session)? = nil,
         offline: @escaping () -> Bool, stopPlayback: @escaping () -> Void) {
        self.enforced = enforced
        self.build = build
        self.defaults = defaults
        self.sessionOverride = session
        self.offline = offline
        self.stopPlayback = stopPlayback
        publicAllowed = build.map { defaults.bool(forKey: Self.publicKey($0)) } ?? false
        checking = enforced && !publicAllowed
    }

    private static func publicKey(_ build: Int) -> String { "sonar.build-access.public.ios.\(build)" }

    /// Внешний сервер в настройках может выдавать собственные токены. Их не отправляем на try-sonar.ru.
    var session: Session {
        if let scope = sessionOverride?() { return scope }
        let account = AccountStore.shared
        guard let base = account.apiBaseURL, base.scheme == origin.scheme, base.host == origin.host,
              (base.port ?? 443) == 443, account.signedIn else { return Session(accountID: nil, token: nil, epoch: account.buildAccessSessionEpoch) }
        return Session(accountID: account.user?.id, token: account.sessionToken, epoch: account.buildAccessSessionEpoch)
    }

    var permitsUse: Bool {
        guard enforced else { return true }
        if publicAllowed { return true }
        guard let lease, lease.valid else { return false }
        if let scope = sessionOverride?() { return lease.session == scope }
        // Аудиотаймер вызывается на обеих деках. Не читаем Keychain и не строим URL на каждом тике.
        let account = AccountStore.shared
        return lease.session.epoch == account.buildAccessSessionEpoch && lease.session.accountID == account.user?.id
    }

    /// Холодная ссылка или системная команда может прийти до первого ответа. Не переносим её в другую сессию.
    func awaitInitialAuthorization(in scope: Session) async -> Bool {
        guard session == scope, !Task.isCancelled else { return false }
        if permitsUse { return true }
        guard checking, !offline() else { return false }
        if request == nil { refresh() }
        while checking, session == scope, !Task.isCancelled, let pending = request {
            let attempt = generation
            await pending.value
            if generation == attempt { break }
        }
        return !Task.isCancelled && session == scope && permitsUse
    }

    func refresh() {
        guard enforced, let build, build > 0 else { return }
        let scope = session
        if offlineLease?.session != scope || offlineLease?.valid == false { offlineLease = nil }
        if let lease, lease.session != scope || !lease.valid { dropLease() }
        generation += 1
        let attempt = generation
        request?.cancel()
        retry?.cancel()
        guard !offline() else {
            checking = false
            applyTransportUnavailable(in: scope)
            return
        }
        stopIfBlocked()
        checking = !permitsUse
        unreachable = false
        request = Task {
            let fetch = await Self.fetch(origin: origin, build: build, token: scope.token)
            guard !Task.isCancelled, generation == attempt, scope == session else { return }
            checking = false
            let now = AppOpen.nowMs()
            switch fetch {
            case let .reply(reply):
                let decision = InstalledBuildAccessPolicy.decide(reply, build: build, signedIn: scope.signedIn, nowMs: now)
                applyVerified(decision, session: scope, nowMs: now)
            case .unavailable:
                applyTransportUnavailable(in: scope)
            case .invalid:
                applyVerified(.invalid, session: scope, nowMs: now)
            }
            retry = Task { [weak self] in
                do { try await ContinuousClock().sleep(for: .seconds(60)) } catch { return }
                self?.refresh()
            }
        }
    }

    /// Только успешно принятый ответ для установленного номера и непрерывной сессии.
    func applyVerified(_ decision: InstalledBuildAccessPolicy.Decision, session scope: Session, nowMs: Int64) {
        guard enforced, let build, session == scope else { return }
        publicAllowed = decision == .permanentPublic
        defaults.set(publicAllowed, forKey: Self.publicKey(build))
        offlineLease = nil
        if case let .lease(milliseconds, offlineMilliseconds) = decision, scope.signedIn, milliseconds > 0,
           milliseconds <= InstalledBuildAccessPolicy.maxLeaseMs, nowMs <= .max - InstalledBuildAccessPolicy.maxOfflineMs {
            let instant = ContinuousClock.now
            func lease(for duration: Int64) -> Lease {
                Lease(session: scope, wallExpiry: nowMs + duration,
                      deadline: instant.advanced(by: .milliseconds(duration)))
            }
            if let offlineMilliseconds, offlineMilliseconds >= milliseconds,
               offlineMilliseconds <= InstalledBuildAccessPolicy.maxOfflineMs {
                offlineLease = lease(for: offlineMilliseconds)
            }
            renew(lease(for: milliseconds))
        } else {
            dropLease()
        }
        stopIfBlocked()
    }

    func applyTransportUnavailable(in scope: Session) {
        guard enforced, session == scope else { return }
        unreachable = true
        if let cached = offlineLease, cached.session == scope, cached.valid, lease != cached {
            renew(cached)
        }
        stopIfBlocked()
    }

    private func stopIfBlocked() {
        if permitsUse {
            stoppedForDenial = false
        } else if !stoppedForDenial {
            stoppedForDenial = true
            stopPlayback()
        }
    }

    private func renew(_ replacement: Lease) {
        expiry?.cancel()
        lease = replacement
        expiry = Task { [weak self] in
            do { try await ContinuousClock().sleep(until: replacement.deadline) } catch { return }
            guard let self, lease == replacement else { return }
            dropLease()
            stopIfBlocked()
            if !offline() { refresh() }
        }
    }

    private func dropLease() {
        expiry?.cancel()
        expiry = nil
        lease = nil
    }

    private enum Fetch: Sendable { case reply(InstalledBuildAccessPolicy.Reply), unavailable, invalid }

    private static func fetch(origin: URL, build: Int, token: String?) async -> Fetch {
        var request = URLRequest(url: origin.appendingPathComponent("api/updates/access/ios/\(build)"),
                                 cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 12)
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        if let token { request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization") }
        let session = URLSession(configuration: Net.configuration(), delegate: SignedUpdateRedirectPolicy(), delegateQueue: nil)
        defer { session.finishTasksAndInvalidate() }
        do {
            let (data, response) = try await session.data(for: request)
            guard let http = response as? HTTPURLResponse else { return .invalid }
            guard http.statusCode == 200, data.count <= 8_192,
                  let reply = try? JSONDecoder().decode(InstalledBuildAccessPolicy.Reply.self, from: data) else { return .invalid }
            return .reply(reply)
        } catch let error as URLError {
            switch error.code {
            case .notConnectedToInternet, .networkConnectionLost, .cannotFindHost, .cannotConnectToHost,
                 .dnsLookupFailed, .timedOut, .dataNotAllowed, .internationalRoamingOff:
                return .unavailable
            default:
                return .invalid
            }
        } catch {
            return .invalid
        }
    }
}
