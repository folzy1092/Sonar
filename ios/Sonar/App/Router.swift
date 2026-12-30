import SwiftUI

/// Куда можно перейти внутри вкладки: страницы плейлистов, артиста, альбома.
enum Route: Hashable {
    var diagnostic: DiagnosticAction {
        switch self {
        case .artist, .artistTracks: .artist
        case .album: .album
        case .friends, .user: .friends
        case .community: .community
        case .rooms: .rooms
        default: .playlist
        }
    }
    case liked
    case downloaded
    /// Вся история «Недавнее».
    case recent
    case playlist(ServicePlaylist, scope: RemoteLibraryScope? = nil)
    /// Свой плейлист Sonar (`PlaylistStore`).
    case sonarPlaylist(id: String)
    /// Умный плейлист (`SmartPlaylistStore`, `sm_…`).
    case smartPlaylist(id: String)
    case artist(ref: String, name: String)
    /// «Все треки» исполнителя с сортировкой (IOS_COMPACT Э6).
    case artistTracks(ref: String, name: String)
    case album(ref: String, title: String)
    /// Подборка Главной целиком («Для вас», «Открытия») — с причиной у треков «Открытий».
    case homeMix(HomeMix)
    /// «Друзья» (этап 4) и профиль другого слушателя по @нику.
    case friends
    case user(username: String)
    /// Плейлист или альбом по ссылке `/p/<код>` (docs/PACK_2.md §7): предпросмотр и «Сохранить к себе».
    case sharedList(code: String)
    /// «Сообщество» (COMMUNITY Э6): друзья сейчас, чаты, слушатели, чарты, популярные плейлисты.
    case community
    /// «Комнаты» — совместное прослушивание (Р5): список, приглашения, очередь, роли. Открывает тост «Войти».
    case rooms
}

/// Подборки Главной (`HomeFeed`).
enum HomeMix: String, Hashable {
    case forYou
    case discoveries
    /// «Капсула дня» (`CapsuleStore`).
    case capsule
}

/// Лист трека: какой трек и можно ли убрать его из списка, где он показан.
struct TrackMenuItem: Identifiable {
    let id = UUID()
    let track: Track
    var remove: (@MainActor () -> Void)?
    var occurrence: PlaylistOccurrence?
    let lookupOwner: String

    @MainActor init(track: Track, remove: (@MainActor () -> Void)? = nil, occurrence: PlaylistOccurrence? = nil) {
        self.track = track
        self.remove = remove
        self.occurrence = occurrence
        lookupOwner = RemoteLibraryScope.ownerKey
    }
}

/// Переходы и общие листы: у каждой вкладки свой стек (как в Shadow — вкладка помнит, где была), лист
/// трека один на всё приложение, плашка-подсказка сверху.
@MainActor
@Observable
final class Router {
    // Каждый переход — лёгкий отклик (Haptics.step): вперёд, назад кнопкой и свайпом, к началу вкладки,
    // плеер открылся или закрылся. Нажатие кнопки перед переходом второго «тыка» не даёт.
    var home = NavigationPath() { didSet { if home.count != oldValue.count { Haptics.step() } } }
    var library = NavigationPath() { didSet { if library.count != oldValue.count { Haptics.step() } } }
    var search = NavigationPath() { didSet { if search.count != oldValue.count { Haptics.step() } } }
    var trackMenu: TrackMenuItem?
    /// Запрос для поиска из другого экрана («Искать вручную» при переносе по ссылке): строка поиска берёт его и очищает.
    private(set) var searchSeed: SearchSeed?

    func requestSearch(_ query: String) {
        searchSeed = SearchSeed(text: query, owner: RemoteLibraryScope.ownerKey,
                                offlineRevision: OfflineMode.shared.revision)
    }

    @discardableResult
    func requestTrackVersions(_ item: TrackMenuItem) -> Bool {
        guard let seed = SearchSeed.forVersions(item.track, originatingOwner: item.lookupOwner,
                                               owner: RemoteLibraryScope.ownerKey,
                                               offlineRevision: OfflineMode.shared.revision,
                                               offline: OfflineFlag.isOn) else { return false }
        searchSeed = seed
        return true
    }

    func takeSearch(_ seed: SearchSeed) -> String? {
        SearchSeed.consume(seed, pending: &searchSeed, owner: RemoteLibraryScope.ownerKey,
                           offlineRevision: OfflineMode.shared.revision)
    }
    /// Открыт полный плеер. Отдельный отклик капсулы нельзя погасить предыдущим нажатием.
    @ObservationIgnored private var openingFromMini = false
    var playerOpen = false {
        didSet {
            guard playerOpen != oldValue else { return }
            Journal.shared.action(playerOpen ? .open : .close, .player)
            if playerOpen && openingFromMini { Haptics.playerOpened() }
            else { Haptics.step() }
        }
    }

    func openPlayerFromMini() {
        guard !playerOpen else { return }
        openingFromMini = true
        defer { openingFromMini = false }
        playerOpen = true
    }
    /// Стек Профиля без пути (экраны настроек открываются ссылками-видами) — к началу его возвращает новый id.
    var profileRoot = UUID() { didSet { Haptics.step() } }
    /// Какой экземпляр корня Профиля сейчас на экране (`nil` — открыт экран настроек поверх или другая вкладка).
    var profileOnTop: UUID?
    /// Просьбы вкладкам прокрутиться к началу: экран следит за своим счётчиком (`HomeView`, `ProfileView`).
    private(set) var topTick: [Tab: Int] = [:]
    private(set) var toast: String?

    @ObservationIgnored private var toastTask: Task<Void, Never>?

    func showMenu(_ track: Track, remove: (@MainActor () -> Void)? = nil) {
        trackMenu = TrackMenuItem(track: track, remove: remove)
    }

    /// Открыть страницу во вкладке; из Профиля — в Медиатеке.
    func push(_ requested: Route, on tab: Tab, chrome: ChromeState) {
        let route: Route
        if case let .playlist(playlist, origin) = requested {
            let scope = origin ?? RemoteLibraryScope.capture(soundCloud: ServiceRegistry.service(of: playlist.ref) == .sc,
                                                              yandex: ServiceRegistry.service(of: playlist.ref) == .ym)
            guard let scope, scope.isCurrent() else { return }
            route = .playlist(playlist, scope: scope)
        } else {
            route = requested
        }
        Journal.shared.action(.open, route.diagnostic)
        // из полного плеера (артист, меню трека) — страница под ним, плеер уезжает
        playerOpen = false
        switch tab {
        case .home: home.append(route)
        case .search: search.append(route)
        case .library: library.append(route)
        case .profile:
            chrome.select(.library)
            library.append(route)
        }
    }

    /// Сколько экранов открыто поверх корня вкладки: больше нуля — вложенный экран (внизу только мини-плеер).
    /// Профиль сюда не входит — его экраны настроек открываются ссылками-видами со своей раскладкой.
    func depth(_ tab: Tab) -> Int {
        switch tab {
        case .home: home.count
        case .library: library.count
        case .search: search.count
        case .profile: 0
        }
    }

    /// Второй тап по выбранной вкладке — к её началу.
    func popToRoot(_ tab: Tab) {
        switch tab {
        case .home: home = NavigationPath()
        case .library: library = NavigationPath()
        case .search: search = NavigationPath()
        case .profile: profileRoot = UUID()
        }
    }

    /// Тап по текущей вкладке: в корень и к началу. Профиль без открытых экранов не пересоздаём — едем вверх
    /// плавно; с открытым экраном новый стек и так начинается сверху.
    func goToTop(_ tab: Tab) {
        if tab != .profile || profileOnTop == nil { popToRoot(tab) }
        topTick[tab, default: 0] += 1
    }

    /// Кнопка тоста: подпись и действие (COMMUNITY Э10 — «Открыть» новый плейлист, «Ещё копия»).
    struct ToastAction: Identifiable {
        let id = UUID()
        let label: String
        let run: @MainActor () -> Void
    }

    private(set) var toastActions: [ToastAction] = []

    private var socialPeer: String?
    private var roomInvitation = false

    func clearNotice(for peer: String? = nil) {
        guard let socialPeer, peer == nil || peer == socialPeer || roomInvitation else { return }
        hideToast()
    }

    func say(_ text: String, seconds: Double = FallbackNotice.otherSeconds, actions: [ToastAction] = [], social: String? = nil, invitation: Bool = false) {
        roomInvitation = invitation
        socialPeer = social.map(FriendsCore.cleanNick)
        toastTask?.cancel()
        withAnimation(Motion.spring) {
            toast = text
            toastActions = actions
        }
        toastTask = Task { [weak self] in
            try? await Task.sleep(for: .seconds(seconds))
            guard !Task.isCancelled else { return }
            withAnimation(Motion.spring) {
                self?.toast = nil
                self?.toastActions = []
            }
        }
    }

    func hideToast() {
        withAnimation(Motion.spring) {
            toast = nil
            toastActions = []
        }
    }

    /// Нажали кнопку тоста: закрыть и выполнить (один раз).
    func runToast(_ action: ToastAction) {
        hideToast()
        action.run()
    }
}
