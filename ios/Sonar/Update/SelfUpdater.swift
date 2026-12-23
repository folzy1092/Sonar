import Foundation
import Observation
import os
import UIKit
import ZipArchive

/// Стадии обновления на устройстве.
enum SelfUpdateStage: Equatable, Sendable {
    case idle
    case downloading(received: Int64, total: Int64)
    case unpacking(Double)
    case signing
    case packing(Double)
    case startingServer
    /// Окно iOS «Установить?» на экране (или должно быть). hint — iOS долго не начинает загрузку.
    case waitingForConfirmation(hint: Bool)
    case sending(sent: Int64, total: Int64)
    /// Вся IPA у iOS — сейчас она закроет Sonar и поставит новую сборку.
    case installing
    case failed(String)

    /// Доля для полосы прогресса; nil — без процентов.
    var fraction: Double? {
        switch self {
        case let .downloading(received, total): total > 0 ? Double(received) / Double(total) : nil
        case let .unpacking(value), let .packing(value): value
        case let .sending(sent, total): total > 0 ? Double(sent) / Double(total) : 0
        case .installing: 1
        default: nil
        }
    }

    /// От запуска локального сервера до установки: играющий звук держит Sonar, и iOS не может его закрыть
    /// за 5 с (SIGKILL 0x8BADF00D). Пока стадия такая — плеер молчит.
    nonisolated var blocksAudio: Bool {
        switch self {
        case .startingServer, .waitingForConfirmation, .sending, .installing: true
        case .idle, .downloading, .unpacking, .signing, .packing, .failed: false
        }
    }
}

/// A handed-off IPA is not proof of installation. Keep the notice in the source app only.
struct PersonalInstallNotice: Codable, Equatable, Sendable {
    private static let key = "sonar.update.personalInstallHandoff"
    let sourceID: String
    let targetID: String
    var acknowledged = false
    var userConfirmedNewCopy: Bool?

    var launchURL: URL? {
        guard sourceID.caseInsensitiveCompare(targetID) != .orderedSame else { return nil }
        return BundlePreparer.personalLaunchURL(bundleID: targetID)
    }

    static func record(sourceID: String?, targetID: String, in defaults: UserDefaults) -> Self? {
        guard let sourceID, !sourceID.isEmpty, !targetID.isEmpty, sourceID != targetID else { return nil }
        let notice = Self(sourceID: sourceID, targetID: targetID)
        notice.save(in: defaults)
        return notice
    }

    static func load(sourceID: String?, from defaults: UserDefaults) -> Self? {
        guard let data = defaults.data(forKey: key),
              let notice = try? JSONDecoder().decode(Self.self, from: data),
              notice.sourceID == sourceID, notice.sourceID != notice.targetID else { return nil }
        return notice
    }

    func save(in defaults: UserDefaults) {
        if let data = try? JSONEncoder().encode(self) { defaults.set(data, forKey: Self.key) }
    }
}

/// «Обновить»: качает объявленную IPA, делает её похожей на установленную копию (`BundlePreparer`),
/// подписывает на устройстве парой из «Обновлений» (zsign), упаковывает и отдаёт iOS через
/// `itms-services` с локального сервера. iOS заменяет приложение; контейнер с данными остаётся, потому что
/// bundle id и команда те же. Порт ShadowSelfUpdater на async/await.
///
/// Установка — как «Semi Local» в IPA Hub (Feather): IPA на http://127.0.0.1, манифест — со своего
/// сервера (запасные — api.palera.in и plist из репо), страница в Safari передаёт ссылку iOS. Что видела установка — в `diagnostics`.
/// Один запуск на всё приложение: уход с экрана его не останавливает.
@MainActor
@Observable
final class SelfUpdater {
    static let shared = SelfUpdater()

    /// Сколько ждать, пока iOS начнёт загрузку после ссылки, прежде чем показать причину.
    static let hintDelay: Duration = .seconds(10)

    private(set) var stage: SelfUpdateStage = .idle
    private(set) var build: Int?
    private(set) var version: String?
    /// The old app was reopened after handing off a separate installation.
    private(set) var hidesPersonalHandoffHint = false

    func hidePersonalHandoffHintOnReturn() {
        guard stage == .installing, didHandOffPersonalCopy else { return }
        hidesPersonalHandoffHint = true
    }

    func continueInOldCopy() {
        acknowledgePersonalInstallNotice()
        guard stage == .installing, didHandOffPersonalCopy, hidesPersonalHandoffHint else { return }
        // No in-place replacement is expected. Keep serving the handed-off payload if iOS retries.
        finish(.idle)
    }

    @ObservationIgnored var visibleUpdateScreens: Set<UUID> = []

    var canPresentPersonalInstallNotice: Bool {
        !isRunning && personalInstallNotice?.acknowledged == false &&
        (hidesPersonalHandoffHint || HomeScreenHint.text(for: stage) == nil)
    }

    @ObservationIgnored private var didHandOffPersonalCopy = false

    private(set) var personalInstallNotice = PersonalInstallNotice.load(
        sourceID: Bundle.main.bundleIdentifier, from: .standard
    )

    func acknowledgePersonalInstallNotice(confirmed: Bool = false) {
        guard var notice = personalInstallNotice else { return }
        notice.acknowledged = true
        if confirmed { notice.userConfirmedNewCopy = true }
        notice.save(in: .standard)
        personalInstallNotice = notice
    }
    /// Подписанная IPA — поделиться и поставить через ESign, если системная установка не стартовала.
    private(set) var signedIPA: URL?
    private(set) var diagnostics: InstallDiagnostics?

    var isRunning: Bool {
        switch stage {
        case .idle, .failed, .installing: false
        default: true
        }
    }

    @ObservationIgnored private var runId = 0
    @ObservationIgnored private var download: IPADownload?
    @ObservationIgnored private var cancelFlag = CancelFlag()
    @ObservationIgnored private var server: InstallServer?
    @ObservationIgnored private var hintTask: Task<Void, Never>?
    @ObservationIgnored private let keepAwake = KeepAwake()
    @ObservationIgnored private var installItem: InstallServer.Item?
    @ObservationIgnored private var installDecision: VerifiedSignedUpdate?
    @ObservationIgnored private var installReviewedAccountID: String?
    @ObservationIgnored private var payloadSession: PayloadSession?
    @ObservationIgnored private var payloadAuthorization: Task<Bool, Never>?

    private struct PayloadSession: Equatable, Sendable {
        let accountID: String
        let token: String
        let channel: String
        let reviewedAccountID: String?

        @MainActor static var current: Self? {
            guard let id = AccountStore.shared.user?.id, let token = AccountStore.shared.sessionToken else { return nil }
            return Self(accountID: id, token: token, channel: UpdateChecker.currentChannel,
                        reviewedAccountID: UpdateChecker.reviewedAccountID)
        }
    }
    @ObservationIgnored private var installLink: URL?
    @ObservationIgnored private var installPageURL: URL?
    /// Ссылку в этом запуске уже показали: уход в неактивное — значит, пришло окно iOS.
    @ObservationIgnored private var didOpen = false
    @ObservationIgnored private var observers: [NSObjectProtocol] = []

    var workDirectory: URL {
        FileManager.default.temporaryDirectory.appendingPathComponent("SonarUpdate", isDirectory: true)
    }

    init() {
        let center = NotificationCenter.default
        observers.append(center.addObserver(forName: UIApplication.willResignActiveNotification, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.appWillResignActive() }
        })
        observers.append(center.addObserver(forName: UIApplication.didBecomeActiveNotification, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.appDidBecomeActive() }
        })
    }

    // MARK: - Запуск и отмена

    func start(_ release: UpdateRelease) {
        guard !isRunning, !OfflineFlag.isOn, release.downloadURL != nil else { return }
        // Клиент больше не ставит входящие сборки GitHub напрямую.
        let reviewed = release.reviewedAccountID
        guard reviewed == UpdateChecker.reviewedAccountID else {
            fail(SelfUpdateError.replaced)
            return
        }
        let strict = reviewed != nil || release.channel == "dev" || UpdateChecker.requiresSignedUpdates
        guard release.github == nil, !strict || release.signed != nil else {
            fail(SelfUpdateError.badSignature)
            return
        }
        runId += 1
        let run = runId
        cleanUp()
        keepAwake.begin()
        build = release.build
        version = release.version
        signedIPA = nil
        diagnostics = nil
        stage = .downloading(received: 0, total: 0)
        let flag = CancelFlag()
        cancelFlag = flag
        let destination = workDirectory.appendingPathComponent("download.ipa")
        let work = workDirectory
        let installed = BundlePreparer.Installed.current()
        let build = release.build
        let title = "Sonar" + (release.version.map { " \($0)" } ?? "")
        Task {
            do {
                // пара, сроки и целевой bundle id — до скачивания: просроченный профиль не должен стоить 100 МБ
                let installedId = installed.bundleId
                let target = try await Task.detached(priority: .userInitiated) {
                    try SigningStore.shared.preflight(installedBundleId: installedId)
                }.value
                guard self.runId == run else { return }
                let selected: UpdateRelease
                if strict {
                    // файла ещё нет: в ленте уже другая сборка или решение снято — это замена, а не подпись
                    guard let announced = release.signed,
                          let fresh = try await Self.freshSignedRelease(),
                          let renewed = fresh.signed, fresh.reviewedAccountID == reviewed,
                          SignedDecisionRules.sameArtifact(announced, renewed),
                          renewed.audience == announced.audience else {
                        throw SelfUpdateError.replaced
                    }
                    selected = fresh
                } else {
                    selected = release
                }
                guard self.runId == run else { return }
                guard let url = selected.downloadURL else { throw SelfUpdateError.badSignature }
                let signed = selected.signed
                let download = IPADownload(destination: destination, signedSize: signed.map { Int64($0.size) }) { [weak self] received, total in
                    Task { @MainActor in
                        guard let self, self.runId == run else { return }
                        self.stage = .downloading(received: received, total: total)
                    }
                }
                self.download = download
                try await download.run(url)
                guard self.runId == run else { return }
                self.download = nil
                // сначала содержимое: «подпись не сошлась» — только если не сошёлся файл
                try await Task.detached(priority: .userInitiated) {
                    if let signed { try signed.verifyIPA(at: destination) }
                }.value
                guard self.runId == run else { return }
                // срок решения мог кончиться, пока качался большой файл
                let afterDownload = try await Self.confirmDecision(signed, reviewed: reviewed)
                guard self.runId == run else { return }
                let progress: @Sendable (SelfUpdateStage) -> Void = { [weak self] stage in
                    Task { @MainActor in
                        guard let self, self.runId == run else { return }
                        self.stage = stage
                    }
                }
                let prepared = try await Task.detached(priority: .userInitiated) {
                    try SelfUpdater.prepare(downloaded: destination, work: work, build: build, installed: installed,
                                            targetBundleId: target, store: .shared, cancelled: { flag.isSet },
                                            progress: progress)
                }.value
                guard self.runId == run else { return }
                let confirmed = try await Self.confirmDecision(afterDownload, reviewed: reviewed)
                guard self.runId == run else { return }
                self.signedIPA = prepared.ipa
                self.installDecision = confirmed
                self.installReviewedAccountID = reviewed
                await self.beginInstall(InstallServer.Item(ipaURL: prepared.ipa, bundleId: target,
                                                           bundleVersion: prepared.bundleVersion, title: title), run: run)
            } catch {
                guard self.runId == run else { return }
                self.cleanUp()
                self.fail(error)
            }
        }
    }

    /// Принять решение (контекст, ревизия, срок). Не подпись: ошибки разбирает `confirmDecision`.
    private static func acceptDecision(_ signed: VerifiedSignedUpdate) throws {
        guard let installed = UpdateChecker.installedBuild else { throw SelfUpdateError.replaced }
        try SignedUpdateReplayStore.shared.accept(signed, accountID: AccountStore.shared.user?.id,
                                                  channel: UpdateChecker.currentChannel, installedBuild: installed)
    }

    /// Решение перед очередным шагом. Срок (15 минут) мог кончиться, пока файл качался и готовился, — тогда берём
    /// свежее решение тем же путём, что первичная проверка, и если оно про тот же файл, продолжаем с ним.
    /// Решения нет или оно про другой файл — `.replaced`; сеть и офлайн — `.network` / `.offline`, файл не считается
    /// подменённым. `.badSignature` — только если не сошлось содержимое или подпись.
    private static func confirmDecision(_ decision: VerifiedSignedUpdate?, reviewed: String?,
                                        forceRefresh: Bool = false) async throws -> VerifiedSignedUpdate? {
        guard reviewed == UpdateChecker.reviewedAccountID else { throw SelfUpdateError.replaced }
        guard let decision else { return nil }
        guard !OfflineFlag.isOn else { throw SelfUpdateError.offline }
        do {
            if !forceRefresh, reviewed == nil, decision.channel != "dev", !SignedDecisionRules.isExpired(decision, nowMS: SignedUpdateVerifier.nowMS()) {
                do {
                    try acceptDecision(decision)
                    return decision
                } catch SignedUpdateError.expired {
                    // срок вышел между проверкой и принятием — берём свежее решение ниже
                }
            }
            let fresh = try await freshSignedRelease()
            guard reviewed == UpdateChecker.reviewedAccountID, fresh?.reviewedAccountID == reviewed,
                  let renewed = SignedDecisionRules.renewed(decision, fresh: fresh?.signed) else {
                throw SelfUpdateError.replaced
            }
            guard !OfflineFlag.isOn else { throw SelfUpdateError.offline }
            try acceptDecision(renewed)
            return renewed
        } catch {
            throw SelfUpdateError.fromDecision(error, conflict: .replaced)
        }
    }

    /// Свежее подписанное решение: тот же запрос и та же полная проверка, что у обычной проверки обновлений.
    private static func freshSignedRelease() async throws -> UpdateRelease? {
        do { return try await UpdateChecker.signedRelease() }
        catch { throw SelfUpdateError.fromDecision(error, conflict: .replaced) }
    }

    func cancel() {
        runId += 1
        cancelFlag.set()
        finish(.idle)
        build = nil
        signedIPA = nil
        diagnostics = nil
        cleanUp()
    }

    // MARK: - Подготовка (не на главном потоке)

    /// Распаковать → подготовить бандл → подписать → проверить подпись → упаковать. Возвращает подписанную IPA.
    /// `targetBundleId` — из профиля (`SigningStore.preflight`), не обязательно id установленной копии.
    nonisolated static func prepare(
        downloaded: URL,
        work: URL,
        build: Int,
        installed: BundlePreparer.Installed,
        targetBundleId: String,
        store: SigningStore,
        cancelled: @Sendable () -> Bool,
        progress: @escaping @Sendable (SelfUpdateStage) -> Void
    ) throws -> (ipa: URL, bundleVersion: String) {
        guard store.isConfigured else { throw SelfUpdateError.notConfigured }
        let root = work.appendingPathComponent("package", isDirectory: true)
        try? FileManager.default.removeItem(at: root)
        progress(.unpacking(0))
        var lastUnzip = -1
        var unzipError: Error?
        let unzipped = SSZipArchive.unzipFile(atPath: downloaded.path, toDestination: root.path, overwrite: true, password: nil,
                                              progressHandler: { _, _, entry, total in
            guard total > 0 else { return }
            let percent = Int(Double(entry) * 100 / Double(total))
            if percent != lastUnzip {
                lastUnzip = percent
                progress(.unpacking(Double(percent) / 100))
            }
        }, completionHandler: { _, _, error in
            unzipError = error
        })
        try? FileManager.default.removeItem(at: downloaded)
        guard !cancelled() else { throw SelfUpdateError.cancelled }
        guard unzipped, let app = BundlePreparer.findApp(inPayloadParent: root) else {
            throw unzipError ?? SelfUpdateError.badArchive
        }
        // профиль на «*» подходит и к виджету — его можно оставить, даже если раньше его не было
        try BundlePreparer.prepare(app: app, installed: installed, profileURL: store.profileURL,
                                   keepNewPlugIns: store.profile?.isWildcard ?? false, targetBundleId: targetBundleId)

        progress(.signing)
        try AppSigner.sign(app: app, store: store)
        guard !cancelled() else { throw SelfUpdateError.cancelled }
        // zsign не умеет проверять: bundle id, профиль внутри и подпись бинарников смотрим сами, до упаковки
        guard let profileData = try? Data(contentsOf: store.profileURL) else {
            throw SignedBundleCheck.Failure.profile(app.lastPathComponent)
        }
        try SignedBundleCheck.verify(app: app, targetBundleId: targetBundleId, profile: profileData)
        let bundleVersion = Bundle(url: app)?.object(forInfoDictionaryKey: "CFBundleVersion") as? String ?? "\(build)"

        progress(.packing(0))
        let ipa = work.appendingPathComponent("Sonar-\(build)-signed.ipa")
        try? FileManager.default.removeItem(at: ipa)
        var lastZip = -1
        // уровень 1: быстро, а IPA остаётся примерно размером со скачанную
        let zipped = SSZipArchive.createZipFile(atPath: ipa.path, withContentsOfDirectory: root.path, keepParentDirectory: false,
                                                compressionLevel: 1, password: nil, aes: false, progressHandler: { entry, total in
            guard total > 0 else { return }
            let percent = Int(Double(entry) * 100 / Double(total))
            if percent != lastZip {
                lastZip = percent
                progress(.packing(Double(percent) / 100))
            }
        })
        try? FileManager.default.removeItem(at: root)
        guard !cancelled() else { throw SelfUpdateError.cancelled }
        guard zipped else { throw SelfUpdateError.packing }
        return (ipa, bundleVersion)
    }

    // MARK: - Установка

    private func beginInstall(_ item: InstallServer.Item, run: Int) async {
        installItem = item
        diagnostics = InstallDiagnostics()
        await startServer(opener: .safariPage, run: run)
    }

    /// Решение ещё годится перед шагом установки (срок мог кончиться, пока ждали). false — шаг не продолжать:
    /// ошибка уже показана или запуск больше не текущий.
    private func confirmInstallDecision(run: Int, forceRefresh: Bool = false) async -> Bool {
        let confirmed: VerifiedSignedUpdate?
        do { confirmed = try await Self.confirmDecision(installDecision, reviewed: installReviewedAccountID, forceRefresh: forceRefresh) }
        catch {
            guard runId == run else { return false }
            failInstall(error)
            return false
        }
        guard runId == run else { return false }
        installDecision = confirmed
        return true
    }

    /// Ошибка после подготовки файла: подмена или замена — файл не нужен; сеть, офлайн и просрочка его не трогают.
    private func failInstall(_ error: Error) {
        if !((error as? SelfUpdateError)?.keepsPreparedFile ?? false) {
            cleanUp()
            signedIPA = nil
        }
        fail(error)
    }

    /// Новый сервер (и порт); ссылки — когда он готов.
    private func startServer(opener: InstallDiagnostics.Opener, run: Int) async {
        guard installItem != nil, await confirmInstallDecision(run: run), let item = installItem else { return }
        hintTask?.cancel()
        server?.stop()
        payloadAuthorization?.cancel()
        payloadAuthorization = nil
        payloadSession = nil
        if let decision = installDecision, decision.channel != "release" {
            guard let scope = PayloadSession.current, scope.channel == decision.channel else {
                failInstall(SelfUpdateError.replaced)
                return
            }
            payloadSession = scope
        }
        let server = InstallServer(item: item)
        self.server = server
        installLink = nil
        installPageURL = nil
        stage = .startingServer
        diagnostics?.opener = opener
        diagnostics?.server = InstallActivity()
        diagnostics?.openResult = nil
        diagnostics?.promptSeen = false
        diagnostics?.serverManifest = .pending
        diagnostics?.externalManifest = nil
        diagnostics?.fallbackManifest = nil

        server.onActivity = { [weak self, weak server] activity in
            Task { @MainActor in
                guard let self, let server, self.isCurrent(server, run: run) else { return }
                self.diagnostics?.server = activity
            }
        }
        if let scope = payloadSession {
            server.authorizePayload = { [weak self, weak server] in
                guard let self, let server else { return false }
                return await self.authorizePayload(server: server, run: run, scope: scope)
            }
        }
        server.onPayloadRequested = { [weak self, weak server] in
            Task { @MainActor in
                guard let self, let server, self.isCurrent(server, run: run) else { return }
                // пользователь нажал «Установить»: iOS качает IPA
                self.hintTask?.cancel()
                InstallPage.shared.hide()
                if case .waitingForConfirmation = self.stage {
                    self.stage = .sending(sent: 0, total: 0)
                }
            }
        }
        server.onPayloadProgress = { [weak self, weak server] sent, total in
            Task { @MainActor in
                guard let self, let server, self.isCurrent(server, run: run), case .sending = self.stage else { return }
                self.stage = .sending(sent: sent, total: total)
            }
        }
        server.onPayloadFinished = { [weak self, weak server] in
            Task { @MainActor in
                guard let self, let server, self.isCurrent(server, run: run) else { return }
                InstallPage.shared.hide()
                if let notice = PersonalInstallNotice.record(
                    sourceID: Bundle.main.bundleIdentifier, targetID: item.bundleId, in: .standard
                ) {
                    self.personalInstallNotice = notice
                    self.didHandOffPersonalCopy = true
                }
                // сервер не гасим: iOS может запросить IPA ещё раз
                self.finish(.installing)
            }
        }
        Task {
            do {
                let port = try await server.start()
                guard self.isCurrent(server, run: run) else { return }
                await self.serverReady(port: port, run: run)
            } catch {
                guard self.isCurrent(server, run: run) else { return }
                self.fail(error)
            }
        }
    }

    /// Обрываем уже открытый локальный порт при смене учётки или ленты, даже если iOS повторит запрос с прежней страницы.
    func invalidateRestrictedPayload() {
        guard let scope = payloadSession, OfflineFlag.isOn || PayloadSession.current != scope else { return }
        failInstall(OfflineFlag.isOn ? SelfUpdateError.offline : SelfUpdateError.replaced)
    }

    private func authorizePayload(server: InstallServer, run: Int, scope: PayloadSession) async -> Bool {
        guard isCurrent(server, run: run), payloadSession == scope else { return false }
        guard !OfflineFlag.isOn, PayloadSession.current == scope else {
            invalidateRestrictedPayload()
            return false
        }
        // HEAD/Range могут прийти одновременно. Общий запрос только пока он выполняется, не кешируем разрешение.
        if let pending = payloadAuthorization {
            let allowed = await pending.value
            return allowed && isCurrent(server, run: run) && PayloadSession.current == scope && !OfflineFlag.isOn
        }
        let pending = Task { [weak self, weak server] in
            guard let self, let server, self.isCurrent(server, run: run), !Task.isCancelled else { return false }
            let allowed = await self.confirmInstallDecision(run: run, forceRefresh: true)
            guard allowed, self.isCurrent(server, run: run), !Task.isCancelled,
                  PayloadSession.current == scope, !OfflineFlag.isOn else { return false }
            return true
        }
        payloadAuthorization = pending
        let allowed = await pending.value
        guard isCurrent(server, run: run) else { return false }
        payloadAuthorization = nil
        return allowed && PayloadSession.current == scope && !OfflineFlag.isOn
    }

    private func isCurrent(_ server: InstallServer, run: Int) -> Bool {
        runId == run && self.server === server
    }

    private func serverReady(port: UInt16, run: Int) async {
        let payload = InstallLinks.payloadURL(port: port)
        guard let item = installItem,
              let manifest = InstallLinks.serverManifestURL(bundleId: item.bundleId, bundleVersion: item.bundleVersion,
                                                             title: item.title, payload: payload),
              let link = InstallLinks.itmsURL(manifest: manifest) else {
            diagnostics?.serverManifest = .failed("bundle id")
            fail(SelfUpdateError.installLink)
            return
        }
        installLink = link
        installPageURL = InstallLinks.pageURL(port: port)
        server?.setPageTarget(link)
        // iOS сама возьмёт манифест по ссылке; спрашиваем первыми — тогда лёгший сервер или VPN видны как причина
        guard let serverOK = await manifestWorks(manifest, payload: payload, timeout: 5, run: run,
                                                 record: { self.diagnostics?.serverManifest = $0 }) else { return }
        if !serverOK {
            if installDecision != nil {
                fail(SelfUpdateError.installLink)
                return
            }
            // свой сервер не ответил — тот же запрос к palera, потом статичный plist из репо под постоянный порт
            let reserves = InstallLinks.reserveManifests(bundleId: item.bundleId, bundleVersion: item.bundleVersion,
                                                         title: item.title, port: port)
            for reserve in reserves {
                guard let reserveLink = InstallLinks.itmsURL(manifest: reserve.manifest) else { continue }
                let field: WritableKeyPath<InstallDiagnostics, InstallDiagnostics.Check?> =
                    reserve.kind == .external ? \.externalManifest : \.fallbackManifest
                guard let ok = await manifestWorks(reserve.manifest, payload: payload, timeout: reserve.timeout, run: run,
                                                   record: { self.diagnostics?[keyPath: field] = $0 }) else { return }
                if ok {
                    installLink = reserveLink
                    server?.setPageTarget(reserveLink)
                    break
                }
            }
        }
        // без манифеста всё равно показываем ссылку: iOS может его получить, а причина будет в подсказке
        await present(run: run)
    }

    /// Проверяет манифест и пишет итог в диагностику: true — годен, false — нет, nil — запуск уже не текущий.
    private func manifestWorks(_ manifest: URL, payload: URL, timeout: TimeInterval, run: Int,
                               record: (InstallDiagnostics.Check) -> Void) async -> Bool? {
        record(.pending)
        let problem = await Self.manifestProblem(manifest, payload: payload, timeout: timeout, signed: installDecision != nil)
        guard runId == run else { return nil }
        record(problem.map { .failed($0) } ?? .ok)
        return problem == nil
    }

    /// Свой GET манифеста: nil — это plist для нашей IPA, иначе коротко, что не так.
    private nonisolated static func manifestProblem(_ url: URL, payload: URL, timeout: TimeInterval, signed: Bool) async -> String? {
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: timeout)
        request.setValue("Sonar", forHTTPHeaderField: "User-Agent")
        do {
            let session = signed ? URLSession(configuration: Net.configuration(), delegate: SignedUpdateRedirectPolicy(), delegateQueue: nil) : .shared
            defer { if signed { session.finishTasksAndInvalidate() } }
            let (data, response) = try await session.data(for: request)
            return InstallLinks.manifestProblem(data: data, statusCode: (response as? HTTPURLResponse)?.statusCode,
                                                error: nil, payload: payload)
        } catch {
            return InstallLinks.manifestProblem(data: nil, statusCode: nil, error: error, payload: payload)
        }
    }

    /// Показывает ссылку установки: страницу в Safari или `UIApplication.open`.
    private func present(run: Int) async {
        guard installLink != nil, await confirmInstallDecision(run: run), let link = installLink else { return }
        stage = .waitingForConfirmation(hint: false)
        diagnostics?.openResult = nil
        diagnostics?.promptSeen = false
        didOpen = true
        armHint(run: run)
        switch diagnostics?.opener ?? .openURL {
        case .safariPage:
            if let installPageURL { InstallPage.shared.show(installPageURL) }
        case .openURL:
            InstallPage.shared.hide()
            Task {
                let opened = await UIApplication.shared.open(link)
                guard self.runId == run else { return }
                self.diagnostics?.openResult = opened
            }
        }
    }

    /// iOS не начала загрузку за `hintDelay` после ссылки — под статусом причина.
    private func armHint(run: Int) {
        hintTask?.cancel()
        hintTask = Task { [weak self] in
            try? await Task.sleep(for: SelfUpdater.hintDelay)
            guard !Task.isCancelled, let self, self.runId == run,
                  case .waitingForConfirmation(hint: false) = self.stage else { return }
            if let server = self.server {
                let activity = await server.snapshot()
                guard self.runId == run else { return }
                self.diagnostics?.server = activity
                if activity.payloadRequested { return }
            }
            // страница никуда не привела: причина и кнопки — под статусом; уход из приложения отсюда
            // (поменять VPN) — это уже не окно установки
            InstallPage.shared.hide()
            self.didOpen = false
            self.stage = .waitingForConfirmation(hint: true)
        }
    }

    /// «Показать окно установки»: окно закрыли или оно не пришло.
    func retryInstallPrompt() {
        guard case .waitingForConfirmation = stage, let server, let diagnostics else { return }
        let run = runId
        Task {
            let activity = await server.snapshot()
            guard self.runId == run, self.server === server else { return }
            self.diagnostics?.server = activity
            guard activity.isReady else {
                // сервер остановился (Sonar был в фоне или порт заняли) — новый сервер, порт и ссылки
                await self.startServer(opener: diagnostics.opener, run: run)
                return
            }
            // в прошлый раз окна не было — другой способ открыть ссылку
            if !diagnostics.promptSeen {
                self.diagnostics?.opener = diagnostics.opener == .safariPage ? .openURL : .safariPage
            }
            await self.present(run: run)
        }
    }

    /// Системное окно установки закрыло приложение — значит, оно появилось. Только пока ссылка свежая:
    /// когда подсказка уже на экране, пользователь уходит сам.
    private func appWillResignActive() {
        guard case .waitingForConfirmation(hint: false) = stage, didOpen else { return }
        hintTask?.cancel()
        diagnostics?.promptSeen = true
    }

    /// Вернулись из окна: «Установить» вскоре начнёт загрузку, «Отмена» — нет.
    private func appDidBecomeActive() {
        if isRunning { keepAwake.renew() }
        guard case .waitingForConfirmation(hint: false) = stage, let diagnostics, diagnostics.promptSeen,
              !diagnostics.server.payloadRequested else { return }
        armHint(run: runId)
    }

    // MARK: - Состояние

    private func fail(_ error: Error) {
        if (error as? SelfUpdateError) == .cancelled { return }
        let text: String
        if let described = error as? UpdateMessage {
            // GitHub, проверки пары и подписанной сборки: ключ и параметры переводятся целиком
            text = t(described.messageKey, described.messageParams)
        } else {
            text = t(error is SignedUpdateError ? "Подпись обновления не сошлась — файл не установлен" : error.localizedDescription)
        }
        finish(.failed(text))
        payloadAuthorization?.cancel()
        payloadAuthorization = nil
        payloadSession = nil
        server?.stop()
        server = nil
        InstallPage.shared.hide()
    }

    /// Конец запуска: экран снова может гаснуть.
    private func finish(_ stage: SelfUpdateStage) {
        hintTask?.cancel()
        hintTask = nil
        keepAwake.end()
        self.stage = stage
    }

    private func cleanUp() {
        didHandOffPersonalCopy = false
        hidesPersonalHandoffHint = false
        payloadAuthorization?.cancel()
        payloadAuthorization = nil
        payloadSession = nil
        download?.cancel()
        download = nil
        server?.stop()
        server = nil
        InstallPage.shared.hide()
        installItem = nil
        installDecision = nil
        installReviewedAccountID = nil
        installLink = nil
        installPageURL = nil
        didOpen = false
        try? FileManager.default.removeItem(at: workDirectory)
    }
}

enum SelfUpdateError: LocalizedError, Equatable, Sendable {
    case notConfigured
    case badArchive
    /// Только несовпадение подписи или содержимого файла; просрочка решения, замена, сеть и офлайн — не она.
    case badSignature
    /// Решение снято, заменено или просрочено, а свежее — про другой файл.
    case replaced
    /// Срок решения вышел, а свежее взять не удалось.
    case expired
    case network
    /// Включили офлайн-режим: файл остаётся, проверка решения — когда сеть вернётся.
    case offline
    /// Сервер не знает объявленных сборок (404).
    case notFound
    case serverStatus(Int)
    case downloadFailed
    case packing
    case http(Int)
    case installLink
    case cancelled

    var errorDescription: String? {
        switch self {
        case .notConfigured: "Добавь сертификат и профиль в «Обновлениях»."
        case .badArchive: "Скачанный файл — не IPA Sonar."
        case .badSignature: "Подпись обновления не сошлась — файл не установлен"
        case .replaced: "Обновление отменено или заменено — проверь ещё раз"
        case .expired: "Решение об обновлении устарело — проверь ещё раз"
        case .network: "Нет связи с сервером обновлений"
        case .offline: "Офлайн-режим: проверка выключена"
        case .notFound: "Объявленных сборок пока нет"
        case let .serverStatus(status): "Сервер обновлений ответил \(status)"
        case .downloadFailed: "Нет связи с сервером обновлений"
        case .packing: "Не удалось упаковать подписанную IPA."
        case let .http(status): "Сервер вернул \(status) при загрузке IPA."
        case .installLink: "Не удалось составить ссылку установки. Поделись подписанной IPA и поставь её через ESign."
        case .cancelled: "Отменено."
        }
    }

    /// Фоновая проверка про такое молчит: сеть и офлайн — не повод пугать пользователя.
    nonisolated var isTransient: Bool {
        switch self {
        case .network, .offline, .serverStatus(500 ... 599): true
        default: false
        }
    }

    /// Файл уже проверен по хешу и не подменён: сеть, офлайн и просрочка его не выбрасывают.
    nonisolated var keepsPreparedFile: Bool {
        switch self {
        case .network, .offline, .expired, .serverStatus(500 ... 599): true
        default: false
        }
    }

    /// Ошибка проверки подписанного решения → причина для экрана. `conflict` — во что превратить решение, которое
    /// не подошло по ревизии или области: при первичной проверке это подпись, при установке — замена.
    /// Менять в обоих местах: Android `ApkInstaller.confirmDownloaded`, Windows `update_commands.rs`.
    nonisolated static func fromDecision(_ error: Error, conflict: SelfUpdateError) -> SelfUpdateError {
        if let known = error as? SelfUpdateError { return known }
        if error is CancellationError { return .cancelled }
        if error is URLError { return .network }
        guard let signedError = error as? SignedUpdateError else { return .badSignature }
        switch signedError {
        case .expired: return .expired
        case .replay, .invalidContext: return conflict
        case .invalidKeys, .invalidManifest, .invalidSignature, .invalidArtifact: return .badSignature
        }
    }
}

/// Флаг отмены для шагов, которые идут не на главном потоке.
final class CancelFlag: Sendable {
    private let lock = OSAllocatedUnfairLock(initialState: false)

    var isSet: Bool { lock.withLock { $0 } }

    func set() {
        lock.withLock { $0 = true }
    }
}

/// Не гасить экран и не засыпать, пока готовится и уходит IPA: iOS забирает её с локального сервера, а
/// он умирает, когда приложение приостановлено. Фоновое время — около 30 с; кончилось — вернувшись,
/// берём новое.
@MainActor
final class KeepAwake {
    private var task: UIBackgroundTaskIdentifier = .invalid
    private var active = false

    func begin() {
        active = true
        UIApplication.shared.isIdleTimerDisabled = true
        renew()
    }

    func renew() {
        guard active, task == .invalid else { return }
        task = UIApplication.shared.beginBackgroundTask(withName: "Sonar update") { [weak self] in
            MainActor.assumeIsolated { self?.endTask() }
        }
    }

    func end() {
        active = false
        UIApplication.shared.isIdleTimerDisabled = false
        endTask()
    }

    private func endTask() {
        guard task != .invalid else { return }
        UIApplication.shared.endBackgroundTask(task)
        task = .invalid
    }
}

/// Загрузка IPA с прогрессом (делегат URLSession — колбэки на его последовательной очереди).
final class IPADownload: NSObject, URLSessionDownloadDelegate, @unchecked Sendable {
    private let destination: URL
    private let progress: @Sendable (Int64, Int64) -> Void
    private let signedSize: Int64?
    /// Сборка с GitHub (канал dev): размер из GitHub, редиректы только на хосты GitHub, без cookies; ошибки —
    /// `GitHubBuilds.Failure`.
    private let githubSize: Int64?
    private var session: URLSession?
    private var continuation: CheckedContinuation<Void, Error>?
    private var movedError: Error?
    private var didMove = false
    private var lastPermille: Int64 = -1

    init(destination: URL, signedSize: Int64? = nil, githubSize: Int64? = nil,
         progress: @escaping @Sendable (Int64, Int64) -> Void) {
        self.destination = destination
        self.signedSize = signedSize
        self.githubSize = githubSize
        self.progress = progress
    }

    func run(_ url: URL) async throws {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            // продолжение — до старта задачи: делегат не может ответить раньше
            self.continuation = continuation
            let configuration = githubSize == nil ? Net.configuration() : GitHubBuilds.sessionConfiguration(timeout: 60)
            configuration.timeoutIntervalForRequest = 60
            if githubSize != nil { configuration.timeoutIntervalForResource = 30 * 60 }
            configuration.requestCachePolicy = .reloadIgnoringLocalCacheData
            let queue = OperationQueue()
            queue.maxConcurrentOperationCount = 1
            let session = URLSession(configuration: configuration, delegate: self, delegateQueue: queue)
            self.session = session
            session.downloadTask(with: url).resume()
        }
    }

    func cancel() {
        session?.invalidateAndCancel()
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping @Sendable (URLRequest?) -> Void) {
        if githubSize != nil {
            guard GitHubBuilds.allowsRedirect(to: request.url) else {
                completionHandler(nil)
                return
            }
            var clean = request
            clean.setValue(nil, forHTTPHeaderField: "Authorization")
            clean.setValue(nil, forHTTPHeaderField: "Cookie")
            clean.httpShouldHandleCookies = false
            completionHandler(clean)
            return
        }
        completionHandler(signedSize == nil ? request : nil)
    }

    func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask, didWriteData bytesWritten: Int64,
                    totalBytesWritten: Int64, totalBytesExpectedToWrite: Int64) {
        if signedSize != nil, OfflineFlag.isOn {
            movedError = SelfUpdateError.offline
            downloadTask.cancel()
            return
        }
        if let signedSize, totalBytesWritten > signedSize {
            movedError = SelfUpdateError.badSignature
            downloadTask.cancel()
            return
        }
        if let githubSize {
            if OfflineFlag.isOn {
                movedError = GitHubBuilds.Failure.offline
                downloadTask.cancel()
                return
            }
            if totalBytesWritten > githubSize {
                movedError = GitHubBuilds.Failure.verification
                downloadTask.cancel()
                return
            }
        }
        // вызывается на каждый пакет — экрану хватит шага 0,1 %
        let total = max(totalBytesExpectedToWrite, 0)
        let permille = total > 0 ? totalBytesWritten * 1000 / total : totalBytesWritten / (1024 * 1024)
        if permille != lastPermille {
            lastPermille = permille
            progress(totalBytesWritten, total)
        }
    }

    func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask, didFinishDownloadingTo location: URL) {
        if let response = downloadTask.response as? HTTPURLResponse, !(200 ..< 300).contains(response.statusCode) {
            if githubSize != nil {
                var headers: [String: String] = [:]
                for (key, value) in response.allHeaderFields {
                    if let name = key as? String, let text = value as? String { headers[name.lowercased()] = text }
                }
                movedError = GitHubBuilds.failure(for: GitHubReply(status: response.statusCode, headers: headers), now: Date())
                    ?? GitHubBuilds.Failure.unavailable
            } else {
                movedError = SelfUpdateError.http(response.statusCode)
            }
            return
        }
        do {
            try FileManager.default.createDirectory(at: destination.deletingLastPathComponent(), withIntermediateDirectories: true)
            try? FileManager.default.removeItem(at: destination)
            try FileManager.default.moveItem(at: location, to: destination)
            didMove = true
        } catch {
            movedError = error
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        session.finishTasksAndInvalidate()
        let result: Result<Void, Error>
        if let movedError {
            result = .failure(movedError)
        } else if let error {
            let failure: Error
            if githubSize != nil {
                failure = GitHubBuilds.failure(transport: error)
            } else if signedSize != nil {
                failure = SelfUpdateError.downloadFailed
            } else {
                failure = error
            }
            result = .failure((error as? URLError)?.code == .cancelled ? SelfUpdateError.cancelled : failure)
        } else if !didMove {
            result = .failure(SelfUpdateError.badArchive)
        } else {
            result = .success(())
        }
        continuation?.resume(with: result)
        continuation = nil
    }
}
