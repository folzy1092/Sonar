import Foundation
import Observation

/// Синк в приложении: обмен раз в 2 минуты и через несколько секунд после своей правки. С кем — `SyncTarget`:
/// сервер Sonar, если он включён и вошли; без входа — ПК, к которому телефон привязан пультом (синк по
/// Wi‑Fi, `LANSyncTransport`); ни того ни другого или офлайн-режим — не делает ничего (ни одного запроса).
/// Запуск — `SyncService.shared.start()` при старте приложения и после входа пульта.
@MainActor
@Observable
final class SyncService {
    static let shared = SyncService()

    static let interval: Duration = .seconds(120)
    static let debounce: Duration = .seconds(4)

    private(set) var syncing = false
    private(set) var lastSyncAt: Date?
    private(set) var lastReport: SyncReport?
    private(set) var lastError: String?
    /// С кем был последний обмен (для настроек).
    private(set) var target: SyncTarget = .none

    /// Неотправленных строк. Хранится, а не считается из журнала: журнал не наблюдаемый, и карточка в настройках
    /// иначе не узнала бы, что после правки (до обмена) «всё синхронизировано» уже неправда. Обновляется — `refreshPending`.
    private(set) var pending = 0
    private(set) var pendingPlays = 0

    /// Файл плейлистов или лайков на телефоне не разобрался: они не синкаются (`canScan` адаптеров), пока его не починят.
    var storageDegraded: Bool { PlaylistStore.shared.degraded || LibraryStore.shared.degraded }

    /// С кем синкаемся сейчас — наблюдаемая копия `currentTarget()` для экрана (тот лезет в Связку ключей и не наблюдается).
    /// Обновляется при `start` / выходе и `refreshTarget`.
    private(set) var activeTarget: SyncTarget = .none

    @ObservationIgnored private var engine: SyncEngine?
    @ObservationIgnored private var loop: Task<Void, Never>?
    /// Первый обмен текущего цикла: после входа его ждёт первый запуск (`AccountStore.firstSync`).
    @ObservationIgnored private var firstRound: Task<Void, Never>?
    /// Идущий обмен (`syncNow`): `stop` его отменяет, а первый круг нового цикла дожидается его конца, прежде чем
    /// начать свой, — иначе отменённый обмен с ПК по Wi‑Fi (до 26 с) делал бы «первый обмен» мгновенным пустым.
    @ObservationIgnored private var running: Task<Bool, Never>?
    @ObservationIgnored private var soon: Task<Void, Never>?
    @ObservationIgnored private let account: AccountStore

    init(account: AccountStore? = nil) {
        self.account = account ?? .shared
    }

    private func refreshPending() {
        pending = engine?.journal.pendingCount ?? 0
        pendingPlays = engine?.pendingPlays ?? 0
    }

    /// Пересчитать `activeTarget` (экран зовёт при появлении: настройки сервера и привязка ПК меняются вне `start`).
    func refreshTarget() {
        let now = currentTarget()
        if now != activeTarget { activeTarget = now }
    }

    /// С кем синкаться сейчас.
    func currentTarget() -> SyncTarget {
        SyncTarget.choose(serverReady: account.enabled() && account.signedIn, offline: OfflineFlag.isOn,
                          pc: RemoteSyncPC.load(), hasKey: { RemoteControl.key(for: $0) != nil })
    }

    /// Поднять синк, если есть с кем; иначе — ничего. Можно звать повторно (вход / выход, привязка пульта).
    func start() {
        account.onSessionChange = { [weak self] signedIn in
            if signedIn { self?.startAfterSignIn() } else { self?.stopAndForget() }
        }
        refreshTarget()
        guard activeTarget != .none else {
            stop()
            return
        }
        if engine == nil {
            let made = makeEngine()
            made.replayForeign()
            engine = made
            refreshPending()
        }
        hookStores()
        guard loop == nil else { return }
        let first = Task<Void, Never> { [weak self] in
            guard !Task.isCancelled else { return }
            // прошлый (отменённый) обмен ещё может идти: ждём его, потом — свой; между ожиданием и `syncNow` нет паузы
            while let previous = self?.running { _ = await previous.value }
            guard !Task.isCancelled else { return }
            _ = await self?.syncNow()
        }
        firstRound = first
        loop = Task { [weak self] in
            await first.value
            while !Task.isCancelled {
                try? await Task.sleep(for: Self.interval)
                await self?.syncNow()
            }
        }
    }

    /// Вошли: цикл мог остаться от прошлой цели (ПК по Wi‑Fi) — начинаем заново, чтобы первый обмен с сервером был
    /// отдельной задачей. Её ждёт первый запуск, чтобы не показать «Подключи сервис» тому, у кого входы ещё едут (`CredentialSync`).
    private func startAfterSignIn() {
        stop()
        start()
        account.firstSync = loop == nil ? nil : firstRound
    }

    func stop() {
        loop?.cancel()
        loop = nil
        firstRound?.cancel()
        firstRound = nil
        soon?.cancel()
        soon = nil
        running?.cancel()
        // Ручной обмен выполняется в задаче экрана и не входит в running.
        engine?.invalidateExchanges()
        syncing = false
    }

    /// Выход из аккаунта: журнал забывается (другой аккаунт — чистое слияние), данные на телефоне остаются.
    private func stopAndForget() {
        stop()
        engine?.reset()
        engine = nil
        lastSyncAt = nil
        target = .none
        lastReport = nil
        lastError = nil
        refreshPending()
        refreshTarget()
        AppOpen.clear()
        Task { await CredentialSyncer.shared.reset() }
    }

    /// Входы в сервисы с сервером (`CredentialSync`). Не прошёл — синк данных всё равно удался; 401 — выход.
    private func syncCredentials(_ client: APIClient) async {
        let session = account.sessionStamp
        do {
            if try await CredentialSyncer.shared.run(client: client, vault: account.vault),
               session == account.sessionStamp, !Task.isCancelled {
                NotificationCenter.default.post(name: .servicesChanged, object: nil)
            }
        } catch let error as APIError where error.endsSession {
            guard session == account.sessionStamp, !Task.isCancelled else { return }
            account.sessionEnded(error)
        } catch {
            CrashLog.warn("обмен входами в сервисы не прошёл: \(error.localizedDescription)")
        }
    }

    /// Обмен сейчас (кнопка «Синхронизировать», «потянуть вниз» своего плейлиста). `false` — именно этот обмен
    /// не удался (не прошлая ошибка); не с кем или уже идёт — `true`, показывать нечего.
    @discardableResult
    func syncNow() async -> Bool { await exchange(only: nil) }

    func retry(_ group: SyncEngine.PendingGroup) async {
        _ = await exchange(only: group)
    }

    private func exchange(only: SyncEngine.PendingGroup?) async -> Bool {
        guard running == nil else { return true }
        let task = Task { [self] in
            defer { running = nil }
            return await runExchange(only: only)
        }
        running = task
        return await task.value
    }

    private func runExchange(only: SyncEngine.PendingGroup?) async -> Bool {
        let target = currentTarget()
        guard !Task.isCancelled, !syncing, let engine, let tag = target.tag else { return true }
        if let only {
            guard target == activeTarget, target == self.target, (engine.journal.target ?? "server") == tag,
                  only != .plays || target == .server else { return false }
        } else {
            engine.use(target: tag)
        }
        let generation = engine.exchangeGeneration
        let session = account.sessionStamp
        func current() -> Bool {
            self.engine === engine && engine.exchangeGeneration == generation && account.sessionStamp == session && !Task.isCancelled
        }
        syncing = true
        // остаток считаем до снятия `syncing`: иначе карточка на миг покажет «готово» при ещё не ушедших правках
        defer {
            if self.engine === engine, engine.exchangeGeneration == generation {
                refreshPending()
                syncing = false
            }
        }
        if only == nil { self.target = target }
        do {
            switch target {
            case .server:
                guard let base = account.apiBaseURL, let token = account.sessionToken else { return true }
                let client = APIClient(base: base, token: token)
                let transport = HTTPSyncTransport(client: client)
                if let only {
                    try await engine.retry(only, on: transport)
                    return true
                }
                let report = try await engine.syncOnce(transport)
                guard current() else { return true }
                lastReport = report
                await syncCredentials(client)
                guard current() else { return true }
                await AppOpen.flush(client: client)
                guard current() else { return true }
                await YandexReport.runIfDue(client: client)
            case let .lan(pcID):
                guard let key = RemoteControl.key(for: pcID) else { return true }
                let transport = LANSyncTransport(pcID: pcID, key: key, device: RemoteControl.device,
                                                 known: RemoteControl.shared.target)
                defer { transport.close() }
                if let only {
                    try await engine.retry(only, on: transport)
                    return true
                }
                let report = try await engine.syncOnce(transport)
                guard current() else { return true }
                lastReport = report
            case .none:
                return true
            }
            guard current() else { return true }
            lastSyncAt = Date()
            lastError = nil
            return true
        } catch where !current() {
            // отменили (`stop`, новый цикл): ошибка обрыва — не ошибка синка, `lastError` не трогаем, показывать нечего
            return true
        } catch let error as APIError where error.endsSession {
            account.sessionEnded(error)
        } catch RemoteSyncError.refused("not_paired") {
            // ключ пульта больше не подходит — не стучимся каждые 2 минуты, пока не привяжут заново
            if case let .lan(pcID) = target { RemoteSyncPC.forget(pcID) }
            lastError = t(RemoteSyncError.refused("not_paired").russian)
            stop()
        } catch let error as RemoteSyncError {
            lastError = t(error.russian)
        } catch {
            lastError = error.localizedDescription == APIError.routeMessage
                ? APIError.routeMessage : t("Не удалось синхронизировать. Попробуй ещё раз.")
        }
        return false
    }

    /// Что делать с данными целиком — «Отправить на сервер» / «Получить с сервера» (SPEC §3.10).
    enum Whole: Sendable { case send, take }

    /// Целиком: только с сервером Sonar, не с ПК по Wi‑Fi. `false` — не удалось (текст — в `lastError`).
    @discardableResult
    func syncWhole(_ direction: Whole) async -> Bool {
        guard !syncing, let engine, currentTarget() == .server, let tag = SyncTarget.server.tag,
              let base = account.apiBaseURL, let token = account.sessionToken else {
            lastError = t("Отправить или получить всё целиком можно только с сервером Sonar")
            return false
        }
        soon?.cancel()
        engine.use(target: tag)
        let generation = engine.exchangeGeneration
        let session = account.sessionStamp
        syncing = true
        defer {
            if self.engine === engine, engine.exchangeGeneration == generation {
                refreshPending()
                syncing = false
            }
        }
        target = .server
        let transport = HTTPSyncTransport(client: APIClient(base: base, token: token))
        do {
            let report: SyncReport
            switch direction {
            case .send: report = try await engine.sendAll(transport)
            case .take: report = SyncReport(pulled: try await engine.takeAll(transport))
            }
            guard self.engine === engine, engine.exchangeGeneration == generation,
                  account.sessionStamp == session, !Task.isCancelled else { return false }
            lastReport = report
            lastSyncAt = Date()
            lastError = nil
            return true
        } catch where self.engine !== engine || engine.exchangeGeneration != generation ||
            account.sessionStamp != session || Task.isCancelled {
            return false
        } catch let error as APIError where error.endsSession {
            account.sessionEnded(error)
        } catch {
            lastError = error.localizedDescription == APIError.routeMessage
                ? APIError.routeMessage : t("Не удалось синхронизировать. Попробуй ещё раз.")
        }
        return false
    }

    /// Вернулись в приложение. В фоне iOS усыпляет цикл, и лайки с ПК ждали бы следующего круга (до 2 минут) —
    /// меняемся сразу. Синка ещё нет (вошли, пока были в фоне) — `start` его поднимет.
    func appBecameActive() {
        start()
        Task { await syncNow() }
    }

    /// Уходим в фон: своё неотправленное — сразу, под фоновой задачей, иначе оно ждёт следующего открытия Sonar.
    /// Обмен уже идёт (отложенный после правки или круг цикла) — не обрываем его, а держим фоновую задачу, пока он не
    /// кончится (до `leaveWait`), и досылаем, если что-то осталось.
    func appWillLeave() {
        guard engine != nil, pending > 0 || syncing else { return }
        if !syncing { soon?.cancel() }
        let hold = BackgroundHold.shared.begin("Sonar sync")
        Task {
            var waited: Duration = .zero
            while syncing, waited < Self.leaveWait {
                try? await Task.sleep(for: .milliseconds(200))
                waited += .milliseconds(200)
            }
            if !syncing, pending > 0 { await syncNow() }
            BackgroundHold.shared.end(hold)
        }
    }

    /// Сколько ждать идущий обмен при уходе в фон (фоновой задаче iOS даёт ~30 с).
    static let leaveWait: Duration = .seconds(15)

    /// Человек сам убирает из Любимых много лайков разом (режим выбора, «Найти дубли»): защита от массового удаления
    /// на 10 минут не действует (`SyncEngine.allowMassDelete`). Звать ДО удаления: правка уходит в журнал сразу.
    /// Окно — на любое снятие пачкой (больше одного): сервер считает удаления за 10 минут суммарно, две пачки по 30
    /// уже задевают защиту. Менять в обоих местах: ПК открывает окно так же (`unlikeAll`, `remove_dupes`, очистка).
    func allowMassDelete(removing count: Int) {
        guard count > 1 else { return }
        engine?.allowMassDelete()
    }

    /// Своя правка в хранилище: сразу в журнал (точное `client_ts`), отправка — через несколько секунд.
    func noteLocalChange() {
        guard let engine, !engine.isApplying else { return }
        engine.scan()
        refreshPending()
        soon?.cancel()
        soon = Task { [weak self] in
            try? await Task.sleep(for: Self.debounce)
            guard !Task.isCancelled else { return }
            await self?.syncNow()
        }
    }

    private func hookStores() {
        LibraryStore.shared.onChange = { [weak self] in self?.noteLocalChange() }
        SettingsStore.shared.onChange = { [weak self] key in
            if SyncPolicy.settingSyncs(key) { self?.noteLocalChange() }
        }
        PlayHistory.shared.onChange = { [weak self] in self?.noteLocalChange() }
        PlaylistStore.shared.onChange = { [weak self] in self?.noteLocalChange() }
        WaveEventLog.shared.onChange = { [weak self] in self?.noteLocalChange() }
    }

    private func makeEngine() -> SyncEngine {
        let library = LibraryStore.shared
        let lyrics = LyricsStore.shared
        let now = { Int64(Date().timeIntervalSince1970 * 1000) }
        let artist: (String) -> String? = { ref in
            library.liked.first { $0.ref == ref }?.artist
                ?? PlayHistory.shared.recent.first { $0.ref == ref }?.artist
                ?? PlayLog.shared.tracks[ref]?.artist
        }
        let adapters: [SyncAdapter] = [
            LikesSyncAdapter(library: library, playlists: .shared, now: now),
            DislikesSyncAdapter(library: library, artist: artist, now: now),
            TrackPrefsSyncAdapter(library: library, offsets: { lyrics.offsets },
                                  setOffset: { ref, ms in lyrics.setOffset(LyricsClock.offsetFromMs(ms), for: ref) }),
            SettingsSyncAdapter(settings: .shared),
            PlaylistSyncAdapter(store: .shared, now: now),
            WaveEventSyncAdapter(log: .shared),
        ]
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSTemporaryDirectory())
        return SyncEngine(deviceId: account.vault.deviceId, adapters: adapters,
                          file: base.appendingPathComponent("Sonar/sync.json"),
                          plays: { since in PlayUpload.from(PlayLog.shared.originalRows, since: since, now: Date()) },
                          session: { [account] in
                              let owner = account === AccountStore.shared ? ListeningOwner.current : .unverified
                              return ListeningSession(owner: owner, stamp: account.sessionStamp)
                          },
                          now: now)
    }
}
