import SwiftUI

/// Точка входа. Пока без сервера: приложение работает автономно, как Windows-клиент (SPEC §9) —
/// токены сервисов в Keychain, данные на устройстве.
@main
struct SonarApp: App {
    private let outputLab: Bool

    init() {
        // журнал сбоев — первым делом: ловит сбои и читает отчёт прошлого запуска
        CrashLog.start()
        outputLab = SingleOutputLabLaunch.consumeOnLaunch()
        // офлайн-режим — до любого запроса: сторож сети и флаг из настроек (docs/OFFLINE.md §4.1)
        OfflineMode.bootstrap()
        // Do not create the ordinary playback graph, remote commands or background services in the laboratory.
        guard !outputLab else { return }
        LibraryStore.shared.testingFree = { SonarDeep.testFreeOn }
        LibraryStore.shared.likesFull = { DeepAccess.shared.refuse(t("Тест Free ограничивает Любимые 500 треками. Освободи место или выключи тест.")) }
        // статистика запусков и сбоев (system.reliability_consent, по умолчанию выкл.): наблюдение начинается сразу после журнала
        LaunchTelemetryLive.shared.start()
        // дистанционное отключение функций (сведение; Core/RemoteFlags): сохранённое — сразу, запрос — раз в 30 минут и только онлайн
        RemoteFlags.shared.start()
        // тап по уведомлению «Новинки», которое запустило Sonar с нуля, — делегат нужен до конца запуска
        ReleaseNotifier.installDelegate()
    }

    var body: some Scene {
        WindowGroup {
            if outputLab { SingleOutputPairTestView() }
            else { SonarMainContent() }
        }
        .backgroundTask(.appRefresh(ReleaseNotifier.taskID)) {
            if !outputLab { await ReleaseNotifier.shared.runInBackground() }
        }
    }
}

/// Constructed only in the normal process mode; its PlaybackEngine is never initialized by the lab view.
private struct SonarMainContent: View {
    @State private var chrome = ChromeState()
    @State private var settings = SettingsStore.shared
    @State private var checker = UpdateChecker.shared
    @State private var updater = SelfUpdater.shared
    @State private var signing = SigningModel()
    @State private var engine = PlaybackEngine.shared
    @State private var library = LibraryStore.shared
    @State private var router = Router()
    @State private var releases = ReleaseNotifier.shared
    @State private var offline = OfflineMode.shared
    @State private var waitingForBuildAccess: Task<Void, Never>?
    @State private var checkedServer = false
    @State private var pendingLink: PendingDeepLink?
    @State private var confirmation: PendingDeepLink?
    @Environment(\.scenePhase) private var scenePhase

    /// Приглашение в комнату — тост роутера и переход на экран комнат: хуки нужны с запуска, а не с открытого экрана.
    private func installRoomHooks() {
        let router = router, chrome = chrome
        FriendsStore.clearToast = { [weak router] peer in router?.clearNotice(for: peer) }
        RoomLive.sayHook = { [weak router] text, actions in
            router?.say(text, seconds: Double(RoomLive.toastMs) / 1000, actions: actions.map { action in
                Router.ToastAction(label: action.label, run: action.run)
            }, social: RoomLive.toastPeer, invitation: RoomLive.toastPeer != nil)
        }
        RoomLive.openHook = { [weak router, weak chrome] in
            guard let router, let chrome else { return }
            router.push(.rooms, on: .home, chrome: chrome)
        }
    }

    private var linkState: PendingDeepLink.State {
        let account = AccountStore.shared
        let access = InstalledBuildAccess.shared
        let stamp = account.sessionStamp
        return .init(user: account.signedIn ? account.user?.id : nil, stamp: stamp,
                     checkingServer: stamp.enabled && !offline.isOn && !checkedServer,
                     needsLogin: account.needsGate && !offline.isOn,
                     permitted: access.permitsUse && account.banned == nil,
                     checkingAccess: access.checking, offlineRevision: offline.revision, intent: engine.intentGeneration)
    }

    private func resolveLink(confirming: UUID? = nil) {
        guard var pending = pendingLink, confirming == nil || pending.id == confirming else { return }
        switch pending.resolve(linkState, confirming: confirming) {
        case .wait:
            pendingLink = pending
            confirmation = nil
        case .discard:
            pendingLink = nil
            confirmation = nil
        case .confirm:
            pendingLink = pending
            confirmation = pending
        case let .open(url):
            pendingLink = nil
            confirmation = nil
            openAuthorized(url)
        }
    }

    /// Никогда не переносим намерение на другой профиль. Ссылка авторизации
    /// может завершить текущий вход, она не заменяет ожидаемую карточку.
    private func receive(_ url: URL) {
        // Navigation-only alias: foreground the app without replacing pending authorized deep links.
        if let ownID = Bundle.main.bundleIdentifier, url == BundlePreparer.personalLaunchURL(bundleID: ownID) {
            return
        }
        if let link = DeepLink(url) {
            switch link {
            case .auth:
                DeepLink.handle(url, router: router, chrome: chrome)
                return
            case .album, .user, .track, .moment, .playlist:
                waitingForBuildAccess?.cancel()
                DeepLink.cancelOpening()
                pendingLink = PendingDeepLink(url: url, state: linkState)
                resolveLink()
                return
            default: break
            }
        } else if url.scheme?.lowercased() == "sonar", url.host()?.lowercased() != "settings" {
            return
        }
        pendingLink = nil
        confirmation = nil
        waitingForBuildAccess?.cancel()
        let access = InstalledBuildAccess.shared
        if access.permitsUse {
            openAuthorized(url)
        } else {
            let scope = access.session
            waitingForBuildAccess = Task {
                guard await access.awaitInitialAuthorization(in: scope), !Task.isCancelled else { return }
                openAuthorized(url)
            }
        }
    }

    private func openAuthorized(_ url: URL) {
        if SettingsProfileInbox.shared.handle(url, router: router) { return }
        DeepLink.handle(url, router: router, chrome: chrome)
    }

    var body: some View {
            RootView()
                .environment(chrome)
                .environment(settings)
                .environment(checker)
                .environment(updater)
                .environment(signing)
                .environment(engine)
                .environment(library)
                .environment(router)
                .environment(offline)
                .tint(Theme.accent)
                .task {
                    // аккаунт заблокировали — музыка стоп (экран бана показывают ворота входа)
                    AccountStore.shared.onBanned = { PlaybackEngine.shared.pause() }
                    installRoomHooks()
                    // сервер жив? — ворота входа встают только тогда (AccountStore.needsGate)
                    if !offline.isOn { await AccountStore.shared.checkServer() }
                    checkedServer = true
                    // «Классика» — основной вид: один раз переключаем и прежних пользователей
                    ClassicSwitch.applyOnce(settings)
                    // при запуске и раз в 6 часов (update.auto_check)
                    checker.startAutomatic(settings: settings)
                    // кэш текстов чистится при создании хранилища (неделя / две у Любимых)
                    _ = LyricsStore.shared
                    StorageUsage.applyCoverLimit(settings)
                    // Last.fm убран (docs/LASTFM_EXIT.md): прежний вход и очередь стираются один раз
                    RetiredIntegrations.forgetOnDevice()
                    AppOpen.record(now: AppOpen.nowMs())
                    // обезличенная суточная сводка Sonar Mix и сведения (privacy.improve_mix): через ~30 с и раз в час
                    TelemetryLive.shared.start()
                    // офлайн: ни входа в SoundCloud, ни синка — включат сеть, синк стартует сам (OfflineMode.set)
                    if !offline.isOn {
                        // SoundCloud: тихий вход и плашка «Войди заново», если ключи перестали работать
                        await SoundCloudRelogin.shared.start()
                        Task { await MusicCore.shared.recheckSoundCloudOnForeground() }
                        // сервер: синхронизация и версия устройства — без включённого сервера ничего не делают
                        SyncService.shared.start()
                        // реакции и предложения друзей (PACK_2 §12–§13): раз в минуту, пока Sonar на экране
                        InboxStore.shared.startPolling()
                        await AccountStore.shared.reportLaunch()
                    }
                    await MusicCore.shared.configure(maxKbps: MusicCore.qualityKbps(settings.string("audio.quality")),
                                                     soundCloudViaYandex: settings.bool("audio.sc_via_yandex"),
                                                     youTubeHigh: MusicCore.youTubeHigh(settings.string(YouTubeQuality.key)),
                                                     fallback: FallbackSettings(enabled: settings.bool(FallbackPlan.enabledKey),
                                                                                saved: settings.string(FallbackPlan.orderKey)))
                }
                .onChange(of: scenePhase) { _, phase in
                    // уходим в фон — пока процесс ещё на экране, освежить вход SoundCloud, если не освежали дольше 3 ч (Б3)
                    if phase == .inactive, !offline.isOn {
                        Task { await MusicCore.shared.refreshSoundCloudIfOld(maxAge: 3 * 3600) }
                    }
                    // «открыл плеер» для дашборда — копится и в офлайне, уйдёт после обмена (AppOpen)
                    if phase == .active { AppOpen.record(now: AppOpen.nowMs()) }
                    // синк: свои лайки — на сервер до заморозки, чужие — сразу при возврате (а не через 2 минуты)
                    if phase == .background, !offline.isOn { SyncService.shared.appWillLeave() }
                    if phase == .background { InboxStore.shared.stopPolling() }
                    if phase == .active, !offline.isOn { SyncService.shared.appBecameActive() }
                    if phase == .active, !offline.isOn {
                        checker.checkIfStale(settings: settings)
                        // SoundCloud: освежить вход заранее, пока Sonar на экране (в фоне тихий вход ненадёжен)
                        Task {
                            await MusicCore.shared.recheckSoundCloudOnForeground()
                            await MusicCore.shared.refreshSoundCloudIfOld()
                        }
                        // новинки любимых исполнителей — не чаще раза в 3 ч (notify.releases)
                        Task { await releases.checkIfStale() }
                        InboxStore.shared.startPolling()
                    }
                }
                // тап по уведомлению «Новинки»: альбом — открыть, трек — сыграть
                .onChange(of: releases.pendingURL, initial: true) { _, url in
                    guard let url else { return }
                    releases.pendingURL = nil
                    receive(url)
                }
                // «выйди на рабочий стол» — в своём окне поверх всего (Update/HomeHintWindow.swift)
                .onChange(of: updater.stage, initial: true) { _, stage in
                    HomeHintWindow.shared.update(for: stage)
                    // играющий звук держит Sonar: iOS не может закрыть его за 5 с и убивает установку (SIGKILL 0x8BADF00D)
                    engine.holdForUpdate = stage.blocksAudio
                    if stage.blocksAudio { engine.pause() }
                }
                .onChange(of: pendingLink == nil ? nil : linkState) { _, _ in resolveLink() }
                .alert(item: $confirmation) { entry in
                    Alert(title: Text(t("Открыть ссылку?")),
                          message: Text(t("Ссылка получена до входа в аккаунт.")),
                          primaryButton: .default(Text(t("Открыть"))) { resolveLink(confirming: entry.id) },
                          secondaryButton: .cancel(Text(t("Отмена"))) {
                              if pendingLink?.id == entry.id { pendingLink = nil }
                          })
                }
                .onOpenURL { url in
                    // sonar://play/<liked|wave|quick> (виджет), sonar://auth/<code>, album и track (новинки)
                    receive(url)
                }
    }
}
