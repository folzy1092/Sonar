import SwiftUI
import UIKit

/// Клавиатура полноэкранного входа принадлежит WebKit. Скрытые вкладки не должны
/// перестраивать панели и отступы при переходе с почты на пароль.
@MainActor @Observable
final class RootKeyboard {
    private(set) var covered = false
    private(set) var visible = false

    func setCovered(_ value: Bool) {
        covered = value
        if value { visible = false }
    }

    func setVisible(_ value: Bool) {
        guard !covered, visible != value else { return }
        visible = value
    }
}

/// Корень: четыре вкладки (каждая со своим стеком страниц, состояние живёт при переключении) и снизу
/// своя панель (не системный `TabView`): таб-бар-капсула и мини-плеер, которые при прокрутке вниз
/// перетекают в одну строку (SPEC §4.5, TZ §4.13, `IMG_6768 → 6769`). Сверху — плашка-подсказка,
/// над панелью — «Доступно обновление»; лист трека — один на всё приложение.
struct RootView: View {
    /// Открыта клавиатура — нижняя панель спрятана.
    @State private var keyboard = RootKeyboard()
    @State private var windowWidth: CGFloat = 0
    @Environment(\.horizontalSizeClass) private var sizeClass
    @Environment(\.dynamicTypeSize) private var textSize
    @Environment(ChromeState.self) private var chrome
    @Environment(UpdateChecker.self) private var checker
    @Environment(PlaybackEngine.self) private var engine
    @Environment(Router.self) private var router
    @Environment(SettingsStore.self) private var settings
    @Environment(OfflineMode.self) private var offline
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.scenePhase) private var scenePhase
    @State private var playlistMenu = PlaylistMenuPresenter()
    @State private var showUpdate = false
    @State private var showPersonalInstallNotice = false
    @State private var account = AccountStore.shared
    @State private var buildAccess = InstalledBuildAccess.shared
    /// Нижний системный отступ (полоска «домой»): панели во всю ширину заходят под него.
    @State private var bottomInset: CGFloat = 0

    var body: some View {
        // Вход обязателен, как на ПК (решение владельца 2026-11-26): пока сервер включён, а входа нет, приложение закрыто
        // первым запуском — шаг 1 «аккаунт» (прежние ворота входа), шаг 2 «первый сервис» (`onboardingFlow()`, docs/ONBOARDING.md).
        // Явный офлайн-режим или выключенный сервер скрывают поток; сбой связи — нет. Заблокированному шаг 1 показывает срок и причину.
        // Какой шаг и есть ли он, решает `OnboardingStore.step` (аккаунт, сервер и офлайн-режим ядро читает само).
        Group {
            if buildAccess.permitsUse {
                app.onboardingTips(blocked: tipsBlocked, lift: chromeHeight).onboardingFlow()
            } else if account.signedIn {
                blockedBuild
            } else {
                blockedBuild.onboardingFlow()
            }
        }
        .environment(playlistMenu)
        .environment(keyboard)
        .ignoresSafeArea(.keyboard, edges: keyboard.covered ? .bottom : [])
        .onChange(of: buildAccess.session, initial: true) { _, _ in
            buildAccess.refresh()
            SelfUpdater.shared.invalidateRestrictedPayload()
        }
        .onChange(of: UpdateChecker.currentChannel) { _, _ in SelfUpdater.shared.invalidateRestrictedPayload() }
        .onChange(of: UpdateChecker.reviewedAccountID) { _, _ in SelfUpdater.shared.invalidateRestrictedPayload() }
        .onChange(of: offline.isOn) { _, on in
            buildAccess.refresh()
            SelfUpdater.shared.invalidateRestrictedPayload()
            if !on { Task { await account.checkServer() } }
        }
        .onChange(of: scenePhase, initial: true) { _, phase in
            guard phase == .active else { return }
            SelfUpdater.shared.hidePersonalHandoffHintOnReturn()
            offerPersonalInstallIfPossible()
        }
        .onChange(of: buildAccess.permitsUse) { _, _ in offerPersonalInstallIfPossible() }
        .onChange(of: checker.available?.isRequired) { _, _ in offerPersonalInstallIfPossible() }
        .onChange(of: scenePhase) { _, phase in
            guard phase == .active else { return }
            account.refreshListeningIdentity()
            buildAccess.refresh()
            guard !offline.isOn else { return }
            Task {
                await account.checkServer()
                if account.signedIn, account.reachable { try? await account.refreshMe() }
            }
        }
        .fullScreenCover(isPresented: $showPersonalInstallNotice) {
            PersonalInstallScreen { showPersonalInstallNotice = false }
                .interactiveDismissDisabled()
        }
    }

    private func offerPersonalInstallIfPossible() {
        guard buildAccess.permitsUse, checker.available?.isRequired != true else {
            showPersonalInstallNotice = false
            return
        }
        let updater = SelfUpdater.shared
        guard scenePhase == .active, updater.visibleUpdateScreens.isEmpty,
              updater.canPresentPersonalInstallNotice else { return }
        showPersonalInstallNotice = true
    }

    private var blockedBuild: some View {
        VStack(spacing: 18) {
            Image(systemName: "lock.shield").font(.largeTitle).accessibilityHidden(true)
            if buildAccess.checking { ProgressView() }
            Text(t(buildAccess.checking ? "Проверяю доступ к версии"
                   : buildAccess.unreachable ? "Не удалось проверить доступ к версии" : "У вас нет доступа к этой версии"))
                .font(.headline)
                .multilineTextAlignment(.center)
                .accessibilityAddTraits(.isHeader)
            if offline.isOn {
                Button(t("Выключить офлайн-режим")) { offline.set(false) }
            } else {
                Button(t("Повторить")) { buildAccess.refresh() }.disabled(buildAccess.checking)
            }
            Link(t("Скачать обычную версию"), destination: InstalledBuildAccess.publicDownload)
            if account.signedIn {
                Button(t("Выйти из аккаунта")) { Task { await account.logout() } }
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .padding(24)
        .background { AppBackdrop().ignoresSafeArea() }
    }

    // цепочка модификаторов разбита на части: одной длинной компилятор не успевает вывести тип
    private var app: some View {
        appSheets(appLifecycle(appPresented(appEvents(appChrome))))
    }

    private var sidebarWidth: CGFloat {
        TabletLayout.sidebarWidth(window: windowWidth, tablet: UIDevice.current.userInterfaceIdiom == .pad,
                                  regular: sizeClass == .regular, largeText: textSize.isAccessibilitySize)
    }

    private var appStack: some View {
        TabletColumns(width: sidebarWidth, selection: chrome.tab, activate: { tab in
            guard !chrome.barHidden, !router.playerOpen, playlistMenu.entry == nil else { return }
            if chrome.tab == tab { withAnimation(Motion.spring) { router.goToTop(tab) } }
            else { chrome.select(tab) }
        }) {
            tabContent
        }
        .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { windowWidth = $0 }
    }

    /// Фон, вкладки, всплывашки над нижней панелью и сама панель.
    private var tabContent: some View {
        ZStack(alignment: .bottom) {
            // фон приложения (Интерфейс → Вид → Фон): тема, цвет обложки, сама обложка или своя картинка
            AppBackdrop().ignoresSafeArea()

            ForEach(Tab.allCases) { tab in
                screen(tab)
                    .opacity(chrome.tab == tab ? 1 : 0)
                    .scaleEffect(chrome.tab == tab ? 1 : 0.985)
                    .allowsHitTesting(chrome.tab == tab)
                    .accessibilityHidden(chrome.tab != tab)
            }

            // под панелью — затемнение к низу: строки списка не торчат между мини-плеером и краем (FIXES Э5б §3.2);
            // под всплывашками, а не поверх них
            BottomFade(height: chromeHeight + bottomInset + BottomFade.reach)
                .opacity(barGone ? 0 : 1)
                .animation(BottomChrome.morph, value: chromeHeight)
                .animation(Motion.spring, value: barGone)
                .ignoresSafeArea(edges: .bottom)
                .allowsHitTesting(false)

            if let release = checker.popup {
                UpdatePopup(release: release) {
                    // открыл подробности — значит, увидел: для этой сборки больше не всплываем, бейдж остаётся
                    withAnimation(Motion.spring) { checker.dismissPopup() }
                    showUpdate = true
                }
                .padding(.horizontal, Theme.gutter)
                .padding(.bottom, chromeHeight + 10)
                .transition(.move(edge: .bottom).combined(with: .opacity).combined(with: .scale(scale: 0.96, anchor: .bottom)))
            }

            // офлайн-режим включён — капсула «Офлайн» над нижней панелью, тап выключает (docs/OFFLINE.md §6)
            if offline.isOn, checker.popup == nil {
                OfflinePill(offline: offline)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.horizontal, Theme.gutter)
                    .padding(.bottom, chromeHeight + 10)
                    .offset(y: barGone ? 190 : 0)
                    .opacity(barGone ? 0 : 1)
                    .transition(.opacity.combined(with: .scale(scale: 0.9, anchor: .bottomLeading)))
            }

            // друг предложил трек — карточка над нижней панелью, по одной (PACK_2 §13, `SuggestionCard`)
            if !offline.isOn, checker.popup == nil, !keyboard.visible, let item = InboxStore.shared.waiting.first {
                SuggestionCard(item: item, more: InboxStore.shared.waiting.count - 1)
                    .id(item.id)
                    .padding(.horizontal, Theme.gutter)
                    .padding(.bottom, chromeHeight + 10)
                    .transition(.move(edge: .bottom).combined(with: .opacity))
            }

            // с клавиатурой панель прячется целиком, мини-плеер тоже (FIXES Э5б §3.1); клавиатура ушла — вернулась
            BottomChrome(bottomInset: bottomInset, sidebar: sidebarWidth > 0, miniOccluded: barGone || router.playerOpen) { router.openPlayerFromMini() }
                .padding(.bottom, BottomChrome.edgePadding)
                .offset(y: barGone ? 190 : 0)
                .opacity(barGone ? 0 : 1)
                .allowsHitTesting(!barGone)
                .animation(Motion.spring, value: barGone)
                .ignoresSafeArea(.keyboard)
        }
        .onReceive(NotificationCenter.default.publisher(for: UIResponder.keyboardWillShowNotification)) { _ in
            keyboard.setVisible(true)
        }
        .onReceive(NotificationCenter.default.publisher(for: UIResponder.keyboardWillHideNotification)) { _ in
            keyboard.setVisible(false)
        }
    }

    // В бете вложенный экран тоже передаёт координаты мини-плеера через CoverTransit.
    private var coverFlightEnabled: Bool {
        !barGone && sidebarWidth == 0 && (VisualBeta.enabled || router.depth(chrome.tab) == 0) &&
            settings.bool(LookKey.animations) && PlayerStyle.current(settings) != .large
    }

    /// Панели нет: экран сам её прячет или открыта клавиатура.
    private var barGone: Bool { chrome.barHidden || keyboard.visible }

    /// Подсказки первого запуска молчат: панели нет или поверх приложения лист, плеер, вход SoundCloud.
    private var tipsBlocked: Bool {
        barGone || router.playerOpen || router.trackMenu != nil || playlistMenu.entry != nil || showUpdate || SoundCloudRelogin.shared.signingIn
    }

    /// Сколько нижняя панель занимает сейчас — по тому же правилу сворачивания, что и сама панель.
    private var chromeHeight: CGFloat {
        let hasMini = engine.current != nil || RemoteControl.shared.isActive
        let nested = sidebarWidth > 0 || router.depth(chrome.tab) > 0
        let collapsed = BottomChrome.isCollapsed(chrome.collapsed, hasMini: hasMini, nested: nested,
                                                 allowed: settings.bool(LookKey.tabsCollapse))
        return BottomChrome.visibleHeight(hasMini: hasMini, collapsed: collapsed, nested: nested)
    }

    /// Баннеры сверху, вход SoundCloud, отступ снизу, тема и анимации.
    private var appChrome: some View {
        @Bindable var relogin = SoundCloudRelogin.shared
        let animationsOn = settings.bool(LookKey.animations)
        return appStack
        .overlay(alignment: .top) {
            VStack(spacing: 8) {
                // Dev тестирует как бесплатный пользователь — видно всегда, выход одним нажатием
                if SonarDeep.testFreeOn {
                    FreeTestChip()
                        .transition(.move(edge: .top).combined(with: .opacity))
                }
                // SoundCloud не принял ключи и починить их не вышло (POLISH_PROMPT п. 8)
                if relogin.needed, !offline.isOn {
                    SoundCloudReloginBanner(relogin: relogin)
                        .padding(.horizontal, 16)
                        .transition(.move(edge: .top).combined(with: .opacity))
                }
                // пропала сеть — предложить офлайн-режим (general.offline_suggest); сам режим не включается
                if offline.suggesting {
                    OfflineSuggestBanner(offline: offline)
                        .padding(.horizontal, 16)
                        .transition(.move(edge: .top).combined(with: .opacity))
                }
                if let toast = router.toast {
                    Toast(text: toast, actions: router.toastActions) { router.runToast($0) }
                        .padding(.horizontal, 24)
                        .transition(.move(edge: .top).combined(with: .opacity))
                        .onTapGesture { router.hideToast() }
                }
            }
            .padding(.top, 6)
        }
        .soundCloudLogin(isPresented: $relogin.signingIn) {
            SoundCloudLoginSheet(ignore: relogin.staleToken) { token in
                relogin.connect(token: token, router: router)
            }
        }
        .background {
            GeometryReader { proxy in
                Color.clear
                    .onAppear { bottomInset = proxy.safeAreaInsets.bottom }
                    .onChange(of: proxy.safeAreaInsets.bottom) { _, inset in bottomInset = inset }
            }
        }
        // тема: тёмная / светлая / как в системе — весь интерфейс, системные листы и стекло тоже
        .preferredColorScheme(ThemeStore.shared.colorScheme)
        // «Анимации» выключены — движения короткие и мягкие, без пружин (PLATFORMS.md «Анимации»)
        .transaction { transaction in
            if !animationsOn, transaction.animation != nil {
                transaction.animation = .easeInOut(duration: 0.16)
            }
        }
        .onChange(of: LookInputs(settings), initial: true) { _, _ in syncTheme() }
        .onChange(of: colorScheme) { _, _ in syncTheme() }
        .onChange(of: scenePhase) { _, phase in
            if phase == .active { Journal.shared.action(.foreground); syncTheme() }
            if phase == .background { Journal.shared.action(.background) }
        }
        .animation(.easeInOut(duration: 0.22), value: chrome.tab)
        .animation(Motion.spring, value: checker.popup)
        .animation(Motion.spring, value: InboxStore.shared.waiting.first?.id)
        .animation(Motion.spring, value: DeepAccess.shared.testOwnerID)
    }

    /// Обложка → тема, сообщения плеера, реакций и загрузок → тост.
    private func appEvents(_ content: some View) -> some View {
        content
        .onChange(of: CoverImage.source(engine.current?.coverURL), initial: true) { _, source in
            ThemeStore.shared.follow(cover: source)
        }
        .onChange(of: engine.message) { _, message in
            // в полном плеере сообщение показывает он сам
            if let message, !router.playerOpen {
                let back: [Router.ToastAction]
                if message == t(MixOptions.noMatch) {
                    back = [Router.ToastAction(label: t("Сбросить фильтры")) { MixOptions.resetFilters() }]
                } else {
                    back = engine.offersReturn(message) ? [Router.ToastAction(label: t("Вернуть")) { engine.returnOwn() }] : []
                }
                router.say(message, seconds: FallbackNotice.seconds(for: message, note: engine.fallbackNote), actions: back)
                engine.message = nil
            }
        }
        .onChange(of: AccountStore.shared.sessionStamp) { _, _ in
            router.clearNotice()
            FriendsStore.shared.reset()
            DMStore.shared.resetIfOtherAccount()
            InboxStore.shared.resetIfOtherAccount()
            Task { await InboxStore.shared.load() }
        }
        .onChange(of: InboxStore.shared.toast?.id) { _, _ in
            // реакция друга на мой трек (PACK_2 §12) — тостом; выключается «Реакции друзей на твой трек»
            if let item = InboxStore.shared.toast {
                router.say(InboxCore.reactionText(item), social: item.from.username)
                InboxStore.shared.toast = nil
            }
        }
        .onChange(of: DeepAccess.shared.notice) { _, notice in
            // отказ в функции Sonar Deep (предел плейлистов, сет без подписки, тест Free) — тостом
            if let notice {
                router.say(notice)
                DeepAccess.shared.notice = nil
            }
        }
        .onChange(of: DownloadStore.shared.message) { _, message in
            if let message {
                let downloads = DownloadStore.shared
                if !downloads.noSpace.isEmpty && message == t("Не хватает места для загрузки") {
                    router.say(message, seconds: 8, actions: [Router.ToastAction(label: t("Повторить скачивание")) {
                        downloads.retryAfterCleanup()
                    }])
                } else { router.say(message) }
                downloads.message = nil
            }
        }
    }

    /// Полный плеер, отчёт о сбое, подтверждение входа.
    private func appPresented(_ content: some View) -> some View {
        content
        .playerLayer(isPresented: playlistMenu.entry != nil, animations: settings.bool(LookKey.animations)) {
            if let entry = playlistMenu.entry {
                let sheet = entry.makeSheet()
                PlaylistMenuPanel(preferredHeight: PlaylistSheet.height(rows: sheet.rows.count + (sheet.canEdit ? 2 : 1)),
                                  close: { playlistMenu.close(id: entry.id) }) {
                    sheet
                }
                .id(entry.id)
            }
        }
        .onChange(of: chrome.tab) { _, _ in
            if let id = playlistMenu.entry?.id { playlistMenu.close(id: id) }
        }
        .playerLayer(isPresented: router.playerOpen, animations: settings.bool(LookKey.animations), artworkTransition: true) {
            FullPlayerView()
                .onAppear { Journal.shared.action(.screen, .player) }
                .settingsProfileReview(enabled: router.playerOpen)
        }
        .modifier(CoverFlightLayer(open: router.playerOpen, enabled: coverFlightEnabled))
        .overlay(alignment: .top) {
            if let widget = engine.soundCloudWidget {
                SoundCloudWidgetPanel(widget: widget) { engine.userResume() }
                    .id(ObjectIdentifier(widget))
                    .padding(.top, 52)
            }
        }
        .crashReportSheet()
        .approveLoginOverlay()
        .settingsProfileReview(enabled: !router.playerOpen && router.trackMenu == nil && !showUpdate && !SoundCloudRelogin.shared.signingIn)
    }

    /// Сеть, автоскачивание, журнал сбоев, показ перезаливов.
    private func appLifecycle(_ content: some View) -> some View {
        content
        .onChange(of: NetworkStatus.shared.isOnline) { _, online in
            withAnimation(Motion.spring) { offline.networkChanged(online: online) }
            // При возврате мобильной сети isUnmetered может остаться false.
            DownloadStore.shared.resume()
            RecentCache.shared.resume()
        }
        .onChange(of: engine.isPlaying || engine.isLoading) { _, _ in
            DownloadStore.shared.resume()
            RecentCache.shared.resume()
        }
        .onChange(of: engine.nextTrackPreview?.ref) { _, _ in
            DownloadStore.shared.resume()
        }
        .onChange(of: NetworkStatus.shared.isUnmetered) { _, _ in
            // Wi‑Fi вернулся — очередь «Скачать» продолжает (только Wi‑Fi — `storage.download_wifi_only`)
            DownloadStore.shared.resume()
            RecentCache.shared.resume()
            LikedAutoDownload.fill()
        }
        // Автоскачивание Любимых: при запуске, после лайка и когда офлайн выключили (`storage.auto_download_liked`)
        .onChange(of: LibraryStore.shared.liked.count, initial: true) { _, _ in LikedAutoDownload.fill() }
        .onChange(of: offline.isOn) { _, on in
            if !on {
                ThemeStore.shared.follow(cover: CoverImage.source(engine.current?.coverURL), retryPending: true)
                LikedAutoDownload.fill()
            }
        }
        .animation(Motion.spring, value: offline.isOn)
        .onChange(of: chrome.tab, initial: true) { _, tab in
            Journal.shared.action(.screen, DiagnosticAction(rawValue: tab.rawValue))
        }
        .onChange(of: engine.current?.ref) { _, ref in if let ref { CrashLog.note("трек: \(ref)") } }
        // перезалив «АРТИСТ - ТРЕК»: настоящий артист в плеере (docs/TITLE_SPLIT.md «Показ»)
        .task(id: "\(engine.current?.ref ?? "")|\(engine.current?.artist ?? "")|\(engine.current?.title ?? "")|\(settings.bool(ReuploadDisplay.settingKey))") {
            await ReuploadStore.shared.refresh(engine.current, enabled: settings.bool(ReuploadDisplay.settingKey))
        }
    }

    /// Меню трека и экран обновления.
    private func appSheets(_ content: some View) -> some View {
        @Bindable var router = router
        return content
        .sheet(item: $router.trackMenu) { item in
            TrackSheet(item: item)
        }
        .sheet(isPresented: $showUpdate) {
            NavigationStack { UpdateView() }
                .presentationBackground(Theme.background)
        }
    }

    /// Настройки Вида → `ThemeStore` (поверхность, светлая / тёмная, готовая тема).
    private func syncTheme() {
        ThemeStore.shared.update(LookInputs(settings), systemDark: systemIsDark)
    }

    /// Системная тема телефона — по экрану (окно приложения может быть переопределено настройкой).
    private var systemIsDark: Bool {
        let scene = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first
        return (scene?.screen.traitCollection.userInterfaceStyle ?? .dark) != .light
    }

    @ViewBuilder
    private func screen(_ tab: Tab) -> some View {
        @Bindable var router = router
        switch tab {
        case .home:
            NavigationStack(path: $router.home) {
                HomeView(active: chrome.tab == .home)
                    .routes()
            }
        case .library:
            NavigationStack(path: $router.library) {
                LibraryView().routes()
            }
        case .search:
            NavigationStack(path: $router.search) {
                SearchView().routes()
            }
        case .profile:
            NavigationStack { ProfileView() }
                .id(router.profileRoot)
                .transition(.opacity)
        }
    }
}

extension View {
    /// Страницы внутри вкладки; системная навигационная панель скрыта — у экранов свои круглые кнопки.
    func routes() -> some View {
        toolbar(.hidden, for: .navigationBar)
            .navigationDestination(for: Route.self) { route in
                RouteScreen(route: route)
                    .onAppear { Journal.shared.action(.screen, route.diagnostic) }
                    .toolbar(.hidden, for: .navigationBar)
            }
    }
}

/// Страница по маршруту.
struct RouteScreen: View {
    let route: Route

    var body: some View {
        switch route {
        case .liked: PlaylistScreen(source: .liked)
        case .downloaded: PlaylistScreen(source: .downloaded)
        case .recent: PlaylistScreen(source: .recent)
        case let .playlist(playlist, scope): PlaylistScreen(source: .service(playlist), originScope: scope)
        case let .sonarPlaylist(id): PlaylistScreen(source: .sonar(id))
        case let .smartPlaylist(id): SmartPlaylistScreen(id: id)
        case let .artist(ref, name): ArtistScreen(ref: ref, name: name)
        case let .artistTracks(ref, name): ArtistTracksScreen(ref: ref, name: name)
        case let .album(ref, title): AlbumScreen(ref: ref, title: title)
        case let .homeMix(mix): PlaylistScreen(source: .mix(mix))
        case .friends: FriendsScreen()
        case let .user(username): UserProfileScreen(username: username)
        case let .sharedList(code): SharedListScreen(code: code)
        case .community: CommunityScreen()
        case .rooms: SocialPreviewView()
        }
    }
}

/// Свайп назад от края при скрытой навигационной панели (SwiftUI его иначе выключает).
extension UINavigationController: @retroactive UIGestureRecognizerDelegate {
    override open func viewDidLoad() {
        super.viewDidLoad()
        interactivePopGestureRecognizer?.delegate = self
    }

    public func gestureRecognizerShouldBegin(_ gestureRecognizer: UIGestureRecognizer) -> Bool {
        SwipeIntent.canPop(depth: viewControllers.count, transitioning: transitionCoordinator != nil,
                           presented: presentedViewController != nil || topViewController?.presentedViewController != nil)
    }

    /// У вложенной карусели и строк первым получает шанс системный свайп.
    /// Вне зоны края системный распознаватель сразу отказывает.
    public func gestureRecognizer(_ gestureRecognizer: UIGestureRecognizer,
                                  shouldBeRequiredToFailBy other: UIGestureRecognizer) -> Bool {
        gestureRecognizer === interactivePopGestureRecognizer && other is UIPanGestureRecognizer
            && other !== interactivePopGestureRecognizer && viewControllers.count > 1
    }
}

// MARK: - Нижняя панель

/// Таб-бар и мини-плеер — одни и те же элементы в двух раскладках, поэтому переход плавный: панель
/// вкладок сжимается в круг текущей вкладки, лупа уезжает вправо в свой круг, мини-плеер опускается
/// между ними, сужается и прячет лайк; прочие значки растворяются в левом круге. Пружина ~0,4 с.
/// Прокрутка вверх — обратно (как список чатов в Shadow). Тап по левому кругу только разворачивает панель (`TabTap`).
/// На вложенном экране (плейлист, альбом, артист, «Все треки») — ни кругов, ни таб-бара: мини-плеер на всю ширину
/// (IOS_COMPACT Э4, размеры — макет `design/ios-compact/`: таб-бар 52, мини-плеер 56, зазор 6, круги 52, поля 16).
/// Размеры и раскладка панели — менять во всех местах: Android `android/app/src/main/java/com/folzy/sonar/app/root/BottomChrome.kt`.
/// Стиль панели — Интерфейс → Вкладки (`appearance.tab_style`): плавающая капсула (умолчание),
/// стандартная во всю ширину у края, закруглённая сверху, компактная узкая капсула. Сворачивается — во всех.
struct BottomChrome: View {
    var bottomInset: CGFloat = 0
    var sidebar = false
    var miniOccluded = false
    let openPlayer: @MainActor () -> Void
    @Environment(ChromeState.self) private var chrome
    @Environment(PlaybackEngine.self) private var engine
    @Environment(Router.self) private var router
    @Environment(SettingsStore.self) private var settings
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    static let barHeight: CGFloat = 52
    static let circle: CGFloat = 52
    static let miniHeight: CGFloat = VisualBeta.enabled ? 52 : 56
    static let gap: CGFloat = VisualBeta.enabled ? 4 : 6
    /// Поля панели от краёв экрана; на вложенном экране мини-плеер — с полями `nestedEdge`.
    static let edge: CGFloat = 16
    static let nestedEdge: CGFloat = 12
    /// Отступ панели от нижней границы безопасной зоны.
    static let edgePadding: CGFloat = 2
    static let morph = Animation.spring(response: VisualBeta.enabled ? 0.34 : 0.42, dampingFraction: VisualBeta.enabled ? 0.92 : 0.84)

    /// Сколько панель занимает снизу (для отступов списков и всплывашек).
    /// Нижний отступ прокручиваемых экранов: корень вкладки — под таб-бар и мини-плеер, вложенный — под один мини-плеер
    /// (с запасом, чтобы последняя строка не пряталась под панелью).
    static let rootListInset: CGFloat = barHeight + gap + miniHeight + 30
    static let nestedListInset: CGFloat = miniHeight + 36

    /// Свёрнута ли панель: прокрутка просит (`ChromeState.collapsed`), есть мини-плеер, сворачивание не выключено в
    /// настройках и экран — корень вкладки. Одно правило для панели и для всего, что встаёт над ней.
    static func isCollapsed(_ requested: Bool, hasMini: Bool, nested: Bool, allowed: Bool) -> Bool {
        requested && hasMini && allowed && !nested
    }

    static func visibleHeight(hasMini: Bool, collapsed: Bool, nested: Bool = false) -> CGFloat {
        if nested { return hasMini ? miniHeight : 0 }
        if !hasMini { return barHeight }
        return collapsed ? circle : barHeight + gap + miniHeight
    }

    var body: some View {
        let style = TabBarStyle(rawValue: settings.string(LookKey.tabStyle)) ?? .floating
        let hasMini = engine.current != nil || RemoteControl.shared.isActive
        let nested = sidebar || router.depth(chrome.tab) > 0
        let collapsed = Self.isCollapsed(chrome.collapsed, hasMini: hasMini, nested: nested,
                                         allowed: settings.bool(LookKey.tabsCollapse))
        let adapted = settings.bool(LookKey.tabsAdapt)
        GeometryReader { geo in
            let w = geo.size.width
            let h = geo.size.height
            let g = Self.edge
            let tabs = Tab.allCases
            let barH = VisualBeta.enabled && style == .floating ? Self.barHeight : CGFloat(style.barHeight)
            let barW = CGFloat(style.barWidth(screen: Double(w), gutter: Double(g), tabs: tabs.count))
            let barLeft = (w - barW) / 2
            let cell = barW / CGFloat(tabs.count)
            let r = Self.circle / 2
            let leftX = g + r
            let rightX = w - g - r
            let barCenterY = h - barH / 2
            let rowCenterY = h - r
            let searchCircle = collapsed && chrome.tab != .search
            let miniLeft: CGFloat = nested ? Self.nestedEdge : collapsed ? g + Self.circle + Self.gap : g
            let miniRight: CGFloat = nested ? w - Self.nestedEdge
                : collapsed ? (searchCircle ? w - g - Self.circle - Self.gap : w - g) : w - g
            let miniHeight = collapsed ? Self.circle : Self.miniHeight
            let miniY = nested ? h - Self.miniHeight / 2 : collapsed ? rowCenterY : h - barH - Self.gap - Self.miniHeight / 2
            // панель во всю ширину уходит под полоску «домой» до края экрана
            let extra: CGFloat = style.fullWidth && !collapsed ? bottomInset + Self.edgePadding : 0
            let corners = style.radii(height: Double(barH))
            let top: CGFloat = collapsed ? r : CGFloat(corners.top)
            let bottom: CGFloat = collapsed ? r : CGFloat(corners.bottom)
            let titles = (style.showsTitles || (VisualBeta.enabled && style == .floating)) && !collapsed
            let selectedIndex = tabs.firstIndex(of: chrome.tab) ?? 0
            let searchIndex = tabs.firstIndex(of: .search) ?? 2

            ZStack(alignment: .topLeading) {
                // вкладки и круги; на вложенном экране уходят вниз, остаётся мини-плеер
                Group {
                // панель вкладок ⇄ круг текущей вкладки
                BarSurface(top: top, bottom: bottom, adapted: adapted, edge: style.fullWidth && !collapsed)
                    .frame(width: collapsed ? Self.circle : barW, height: collapsed ? Self.circle : barH + extra)
                    .position(x: collapsed ? leftX : w / 2, y: collapsed ? rowCenterY : barCenterY + extra / 2)

                // подсветка выбранной вкладки — едет за выбором
                Capsule()
                    .fill(Theme.text.opacity(0.09))
                    .frame(width: collapsed ? Self.circle - 8 : cell - (VisualBeta.enabled ? 8 : 12), height: collapsed ? Self.circle - 8 : barH - (VisualBeta.enabled ? 8 : 12))
                    .position(collapsed
                        ? CGPoint(x: leftX, y: rowCenterY)
                        : CGPoint(x: barLeft + cell * (CGFloat(selectedIndex) + 0.5), y: barCenterY))
                    .opacity(collapsed ? 0 : 1)
                    .allowsHitTesting(false)

                // круг поиска: вырастает из лупы панели
                BarSurface(top: r, bottom: r, adapted: adapted)
                    .frame(width: Self.circle, height: Self.circle)
                    .scaleEffect(searchCircle ? 1 : 0.5)
                    .opacity(searchCircle ? 1 : 0)
                    .position(searchCircle
                        ? CGPoint(x: rightX, y: rowCenterY)
                        : CGPoint(x: barLeft + cell * (CGFloat(searchIndex) + 0.5), y: barCenterY))
                    .allowsHitTesting(false)

                ForEach(Array(tabs.enumerated()), id: \.element) { index, tab in
                    let selected = chrome.tab == tab
                    let toRight = collapsed && tab == .search && !selected
                    let visible = !collapsed || selected || toRight
                    Button { tapped(tab, collapsed: collapsed) } label: {
                        TabIcon(tab: tab, selected: selected, title: titles, small: style == .compact || titles)
                            .frame(width: collapsed ? Self.circle : cell, height: collapsed ? Self.circle : barH)
                            .contentShape(Rectangle())
                    }
                        .buttonStyle(.plain)
                        .keyboardShortcut(sidebar ? nil : KeyboardShortcut(tab.shortcut, modifiers: .command))
                        // подсказка первого запуска: значок виден (не спрятан в круг) и панель не ушла вниз
                        .onboardingTip(tab.tipID, active: visible && !nested)
                        .scaleEffect(visible ? 1 : 0.5)
                        .opacity(visible ? 1 : 0)
                        .position(collapsed
                            ? CGPoint(x: toRight ? rightX : leftX, y: rowCenterY)
                            : CGPoint(x: barLeft + cell * (CGFloat(index) + 0.5), y: barCenterY))
                        .allowsHitTesting(visible)
                        .accessibilityLabel(t(tab.title))
                        .accessibilityAddTraits(selected ? [.isButton, .isSelected] : .isButton)
                        .zIndex(selected ? 2 : 1)
                }
                }
                .opacity(nested ? 0 : 1)
                .offset(y: nested ? 40 : 0)
                .allowsHitTesting(!nested)
                .accessibilityHidden(nested)

                if hasMini {
                    MiniPlayer(compact: collapsed, occluded: miniOccluded, open: openPlayer)
                        .frame(width: max(0, miniRight - miniLeft), height: miniHeight)
                        .contentShape(MiniPlayerHitArea(inset: nested ? max(0, SwipeIntent.edgeWidth - miniLeft) : 0))
                        .onboardingTip("player")
                        .position(x: (miniLeft + miniRight) / 2, y: miniY)
                        .transition(.offset(y: 40).combined(with: .opacity))
                        .zIndex(3)
                }
            }
        }
        .frame(height: Self.barHeight + Self.gap + Self.miniHeight)
        .animation(reduceMotion ? .easeInOut(duration: 0.2) : Self.morph, value: collapsed)
        .animation(reduceMotion ? .easeOut(duration: 0.15) : Self.morph, value: chrome.tab)
        .animation(reduceMotion ? .easeOut(duration: 0.15) : Self.morph, value: hasMini)
        .animation(reduceMotion ? .easeInOut(duration: 0.2) : Self.morph, value: nested)
        .onChange(of: nested, initial: true) { _, value in chrome.nested = value }
        .animation(reduceMotion ? .easeInOut(duration: 0.2) : Self.morph, value: style)
    }

    private func tapped(_ tab: Tab, collapsed: Bool) {
        Haptics.tap()
        switch TabTap.of(tab, current: chrome.tab, collapsed: collapsed) {
        case .select:
            chrome.select(tab)
        case .toTop:
            withAnimation(Motion.spring) { router.goToTop(tab) }
        case .expand:
            // левый круг свёрнутой панели — только развернуть, без перехода и прокрутки
            chrome.expand()
        }
    }
}

/// Оставить краю стека тот же отступ для свайпа, что и у строк.
private struct MiniPlayerHitArea: Shape {
    let inset: CGFloat

    func path(in rect: CGRect) -> Path {
        Path(CGRect(x: rect.minX + inset, y: rect.minY, width: max(0, rect.width - inset), height: rect.height))
    }
}

/// Затемнение под нижней панелью: от прозрачного к цвету фона, на высоту панели и чуть выше.
private struct BottomFade: View {
    let height: CGFloat
    @Environment(SettingsStore.self) private var settings
    @Environment(\.accessibilityReduceTransparency) private var reduceTransparency
    @Environment(\.colorSchemeContrast) private var contrast
    /// Сколько затемнение заходит выше панели.
    static let reach: CGFloat = VisualBeta.enabled ? 40 : 28

    var body: some View {
        let alpha = PlayerSurfacePreferences.current(settings).chromeFadeAlpha(
            reduceTransparency: reduceTransparency, increasedContrast: contrast == .increased)
        LinearGradient(colors: VisualBeta.enabled ? [.clear, Theme.background.opacity(alpha), Theme.background] : [Theme.background.opacity(0), Theme.background.opacity(alpha)],
                       startPoint: .top, endPoint: .bottom)
            .frame(height: height)
            .frame(maxHeight: .infinity, alignment: .bottom)
    }
}

/// Значок вкладки: выбранная — заливка цветом текста, остальные — контур приглушённо. В панелях во всю
/// ширину — с подписью снизу.
struct TabIcon: View {
    let tab: Tab
    let selected: Bool
    var title = false
    var small = false
    @Environment(SettingsStore.self) private var settings
    @Environment(\.accessibilityReduceTransparency) private var reduceTransparency
    @Environment(\.colorSchemeContrast) private var contrast

    var body: some View {
        let prefs = PlayerSurfacePreferences.current(settings)
        let clear = prefs.effectiveMaterial(reduceTransparency: reduceTransparency, increasedContrast: contrast == .increased) == .glass
            && settings.string(LookKey.glassType) == GlassType.noBlur.rawValue && prefs.opacity < 50
        VStack(spacing: 3) {
            SonarIcon(VisualBeta.enabled && tab == .profile ? .user : tab.icon, filled: selected, size: VisualBeta.enabled && title ? 20 : (small ? 24 : 27))
            if title {
                Text(t(tab.title))
                    .font(.system(size: VisualBeta.enabled ? 11 : 10, weight: .semibold))
                    .lineLimit(1).minimumScaleFactor(0.82)
                    .transition(.opacity.combined(with: .scale(scale: 0.8, anchor: .top)))
            }
        }
        .foregroundStyle(selected ? (VisualBeta.enabled ? VisualBeta.accent : Theme.text) : (VisualBeta.enabled ? Theme.text : Theme.textSecondary))
        // Мелкий контрастный ореол у знака, не плотная плашка поверх всего списка.
        .shadow(color: clear ? (Theme.isLight ? Color.white : Color.black).opacity(0.9) : .clear, radius: 1.5)
        .scaleEffect(selected ? 1.04 : 1)
    }
}

/// Стекло панели (Интерфейс → Вид → Прозрачность и Тип стекла) и тонкая обводка. Форма — прямоугольник
/// со своими радиусами сверху и снизу: капсула, круг, закруглённые сверху или прямые углы.
struct BarSurface: View {
    let top: CGFloat
    let bottom: CGFloat
    var adapted = false
    /// Панель у края экрана: тень вверх, а не вниз.
    var edge = false

    var body: some View {
        let shape = UnevenRoundedRectangle(topLeadingRadius: top, bottomLeadingRadius: bottom,
                                           bottomTrailingRadius: bottom, topTrailingRadius: top, style: .continuous)
        GlassFill(shape: shape, adapted: adapted, overScrollingContent: true)
            .overlay(shape.stroke(VisualBeta.enabled ? Theme.text.opacity(0.11) : Theme.line, lineWidth: VisualBeta.enabled ? 0.5 : 1))
            .shadow(color: .black.opacity(Theme.isLight ? 0.1 : 0.28), radius: edge ? 10 : 14, y: edge ? -2 : 6)
    }
}
