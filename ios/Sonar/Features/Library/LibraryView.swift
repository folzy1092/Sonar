import SwiftUI

/// «221 трек» / «8 треков».
func tracksCount(_ n: Int) -> String {
    "\(n) " + ruPlural(n, "трек", "трека", "треков")
}

/// Медиатека (`photo_28, 29`, `IMG_6766`): сверху капсула «фильтр · сортировка», поиск и «+»; крупные
/// вкладки Все / Плейлисты / Альбомы / Исполнители; сетка в две колонки — Любимые, Скачанные, свои плейлисты
/// Sonar (`PlaylistStore`, скрытые — только во вкладке «Плейлисты»), плейлисты сервисов («фантомные», пока не
/// перенесены в Sonar), сохранённые альбомы и исполнители с подпиской, затем — из Любимых.
struct LibraryView: View {
    enum Shelf: String, CaseIterable, Identifiable {
        case all = "Все"
        case playlists = "Плейлисты"
        case albums = "Альбомы"
        case artists = "Исполнители"
        var id: String { rawValue }
    }

    enum Sort: String, CaseIterable {
        case added = "По добавлению"
        case title = "По названию"
    }

    enum SourceFilter: String, CaseIterable {
        case all = "Все сервисы"
        case soundcloud = "SoundCloud"
        case yandex = "Яндекс Музыка"
        case youtube = "YouTube Music"

        func keeps(_ ref: String) -> Bool {
            switch self {
            case .all: true
            case .soundcloud: ServiceRegistry.service(of: ref) == .sc
            case .yandex: ServiceRegistry.service(of: ref) == .ym
            case .youtube: ServiceRegistry.service(of: ref) == .yt
            }
        }
    }

    @Environment(LibraryStore.self) private var library
    @Environment(ChromeState.self) private var chrome
    @Environment(Router.self) private var router
    @Environment(OfflineMode.self) private var offline
    @State private var section: Shelf = .all
    @State private var sort: Sort = .added
    @State private var source: SourceFilter = .all
    @State private var searching = false
    @State private var query = ""
    @State private var playlists: [ServicePlaylist] = []
    @State private var playlistFailures: [ServiceID: String] = [:]
    @State private var loadedSoundCloudUID: String?
    @State private var loadedScope: RemoteLibraryScope?
    @State private var playlistLoadID = UUID()
    @State private var creating = false
    @State private var folderSheet: LibraryFolderSheet.Request?
    @State private var smartEditor: SmartDraft?
    @State private var loadingPlaylists = false
    /// Какие сервисы были подключены при последней загрузке плейлистов (подключил новый — перезагрузить).
    @State private var loadedFor: String?
    @State private var loadedAt = Date.distantPast
    @State private var showImport = false
    /// «Перенести по ссылке» — экран переноса со вставленной ссылкой (`ImportScreen`).
    @State private var importRequest: ImportRequest?
    @State private var undoImport: ImportUndo?
    /// Долгое нажатие на свой плейлист → «Переименовать» (COMMUNITY Э10: копию переименовывают как любой свой).
    @State private var renameTarget: SonarPlaylist?
    @State private var nameDraft = ""
    /// Вход в сервис из Медиатеки («не подключено — нажми»).
    @State private var connectService: ServiceSheetItem?
    @FocusState private var searchFocused: Bool
    private var downloads: DownloadStore { DownloadStore.shared }
    private var store: PlaylistStore { PlaylistStore.shared }
    private var smart: SmartPlaylistStore { SmartPlaylistStore.shared }

    @Environment(\.dynamicTypeSize) private var gridType
    @AppStorage(LookKey.largeTypePreview) private var gridLarge = false
    private var columns: [GridItem] {
        VisualBeta.libraryColumns(gridType, enlarged: gridLarge)
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 0) {
                Group {
                    if VisualBeta.enabled { visualTop } else { topBar }
                }
                    .padding(.horizontal, Sp.gutter)
                    .padding(.top, 8)
                if searching || VisualBeta.enabled {
                    searchField
                        .padding(.horizontal, Sp.gutter)
                        .padding(.top, 12)
                        .transition(.move(edge: .top).combined(with: .opacity))
                }
                if VisualBeta.enabled {
                    if section == .all && !searching {
                        visualSections.padding(.horizontal, Sp.gutter).padding(.top, Sp.s1)
                    } else if searching {
                        tabs.padding(.top, Sp.s3)
                    }
                } else {
                    tabs.padding(.top, 16)
                }
                grid
                    .padding(.horizontal, Sp.gutter)
                    .padding(.top, 14)
                    .id(section)
                    .transition(.opacity.combined(with: .offset(y: 10)))
                // плейлисты сервисов — только с сетью (docs/OFFLINE.md §6)
                if section == .all || section == .playlists, !offline.isOn {
                    ServicePlaylistsBlock(
                        playlists: visibleRemotePlaylists.filter { matches($0.title) || matches($0.owner) },
                        moved: Set(store.playlists.compactMap(\.sourceRef)),
                        failures: visibleRemoteFailures,
                        loading: loadingPlaylists,
                        grid: section == .playlists,
                        open: { playlist in
                            guard let loadedScope, loadedScope.isCurrent() else { return }
                            router.push(.playlist(playlist, scope: loadedScope), on: .library, chrome: chrome)
                        },
                        connect: { connectService = ServiceSheetItem(id: $0) }
                    )
                    .padding(.top, 30)
                    .transition(.opacity.combined(with: .offset(y: 10)))
                }
            }
            .padding(.bottom, BottomChrome.rootListInset)
        }
        .scrollIndicators(.hidden)
        .scrollDismissesKeyboard(.immediately)
        .onScrollGeometryChange(for: CGFloat.self) { $0.contentOffset.y + $0.contentInsets.top } action: { _, offset in
            if chrome.tab == .library { chrome.scrolled(to: offset) }
        }
        .pageBackground()
        .animation(Motion.spring, value: section)
        .animation(Motion.spring, value: searching)
        .animation(Motion.spring, value: offline.isOn)
        // офлайн: альбомы и исполнители — каталог сервисов, без сети их нет
        .onChange(of: offline.isOn) { _, on in if on, !shelves.contains(section) { section = .all } }
        .alert(t("Переименовать"), isPresented: Binding(get: { renameTarget != nil }, set: { if !$0 { renameTarget = nil } })) {
            TextField(t("Название"), text: $nameDraft)
            Button(t("Отмена"), role: .cancel) {}
            Button(t("Сохранить")) {
                if let id = renameTarget?.id { store.rename(id, to: nameDraft) }
            }
        }
        .confirmImportUndo($undoImport) { _ in }
        .newPlaylistAlert(isPresented: $creating) { id in
            router.push(.sonarPlaylist(id: id), on: .library, chrome: chrome)
        }
        .sheet(item: $folderSheet) { request in
            LibraryFolderSheet(request: request) { id in
                guard request.owner == .current else { return }
                router.push(.sonarPlaylist(id: id), on: .library, chrome: chrome)
            }
            .presentationDragIndicator(.visible)
            .presentationCornerRadius(30)
            .presentationBackground(Theme.background)
        }
        .sheet(item: $smartEditor) { draft in
            SmartEditorSheet(draft: draft) { id in
                router.push(.smartPlaylist(id: id), on: .library, chrome: chrome)
            }
            .presentationDetents([.large])
            .presentationDragIndicator(.visible)
            .presentationCornerRadius(30)
            .presentationBackground(Theme.background)
        }
        // вкладка живёт всё время: подключил сервис в Профиле — при возвращении плейлисты подтянутся
        .onAppear { Task { await reloadPlaylists(force: false) } }
        .pullRefresh { await reloadPlaylists(force: true) }
        .onReceive(NotificationCenter.default.publisher(for: .servicesChanged)) { _ in
            invalidateRemoteShelf()
            Task { await reloadPlaylists(force: true) }
        }
        .onChange(of: remoteShelfOwner) { _, _ in
            invalidateRemoteShelf()
            Task { await reloadPlaylists(force: true) }
        }
        .onChange(of: offline.isOn) { _, on in if !on { Task { await reloadPlaylists(force: false) } } }
        .sheet(isPresented: $showImport) {
            ImportPlaylistsSheet(playlists: visibleRemotePlaylists, failures: visibleRemoteFailures, scope: loadedScope) { id in
                connectService = ServiceSheetItem(id: id)
            }
            .presentationDetents([.large])
            .presentationDragIndicator(.visible)
            .presentationCornerRadius(30)
            .presentationBackground(Theme.background)
        }
        .importSheet($importRequest)
        .sheet(item: $connectService, onDismiss: { Task { await reloadPlaylists(force: true) } }) { item in
            NavigationStack { ServicesView(only: LibraryServices.settingsService(item.id)) }
                .presentationDragIndicator(.visible)
                .presentationBackground(Theme.background)
        }
    }

    // MARK: - Шапка

    private var createMenu: some View {
            Menu {
                Button(t("Новый плейлист")) { creating = true }
                Button(t("Умный плейлист — по правилам")) { smartEditor = .blank }
                if !offline.isOn { Button(t("Импорт из сервисов")) { showImport = true } }
                if !offline.isOn { Button(t("Перенести по ссылке")) { importRequest = ImportRequest(link: nil) } }
            } label: {
                SonarIcon(.plus, size: 22)
                    .foregroundStyle(Theme.text)
                    .frame(width: VisualBeta.enabled ? 44 : 52, height: VisualBeta.enabled ? 44 : 52)
                    .background(Theme.raised.opacity(0.92), in: Circle())
            }
            .accessibilityLabel(t("Новый плейлист"))
    }

    private var visualTop: some View {
        VStack(spacing: 0) {
            if gridType.isAccessibilitySize {
                VisualPageTitle(section == .all ? "Медиатека" : section.rawValue)
            }
            visualTools
        }
    }

    private var visualTools: some View {
        HStack(spacing: Sp.s2) {
            if section != .all {
                Button { section = .all } label: {
                    SonarIcon(.back, size: 20).foregroundStyle(Theme.text).visualTool()
                }
                .accessibilityLabel(t("Медиатека"))
            }
            if gridType.isAccessibilitySize {
                Spacer(minLength: 0)
            } else {
                VisualPageTitle(section == .all ? "Медиатека" : section.rawValue)
            }
            createMenu
            Menu {
                Picker(t("Сервис"), selection: $source) {
                    ForEach(SourceFilter.allCases, id: \.self) { Text(t($0.rawValue)).tag($0) }
                }
                Picker(t("Сортировка"), selection: $sort) {
                    ForEach(Sort.allCases, id: \.self) { Text(t($0.rawValue)).tag($0) }
                }
            } label: {
                SonarIcon(.moreH, size: 22)
                    .foregroundStyle(source == .all && sort == .added ? Theme.text : VisualBeta.accent)
                    .visualTool()
            }
            .accessibilityLabel([t("Фильтр по сервису"), t("Сортировка")].joined(separator: ", "))
        }
    }

    private func category(_ title: String, _ icon: IconName, count: Int? = nil,
                          action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: Sp.s3) {
                SonarIcon(icon, size: 23).foregroundStyle(VisualBeta.accent).frame(width: 26)
                Text(t(title)).sonarFont(.sub, weight: .regular).foregroundStyle(Theme.text)
                    .multilineTextAlignment(.leading)
                Spacer(minLength: 0)
                if let count { Text(String(count)).sonarFont(.body).foregroundStyle(Theme.textSecondary) }
                SonarIcon(.chevronRight, size: 18).foregroundStyle(Theme.textSecondary)
            }
            .frame(minHeight: Ctl.l).contentShape(Rectangle())
            .overlay(alignment: .bottom) { Divider().padding(.leading, 38) }
        }
        .buttonStyle(PressableStyle())
    }

    private var visualSections: some View {
        VStack(alignment: .leading, spacing: 0) {
            category("Любимые", .heart, count: offline.isOn ? nil : library.liked.count) {
                router.push(.liked, on: .library, chrome: chrome)
            }
            category("Плейлисты", .queue) { section = .playlists }
            if !offline.isOn {
                category("Альбомы", .album) { section = .albums }
                category("Исполнители", .mic) { section = .artists }
            }
            if !downloads.downloaded.isEmpty {
                category("Скачанное", .download, count: downloads.downloaded.count) {
                    router.push(.downloaded, on: .library, chrome: chrome)
                }
            }
            if !ownPlaylists.isEmpty || !smartPlaylists.isEmpty || (!offline.isOn && (!albums.isEmpty || !artists.isEmpty)) {
                Text(t(sort == .added ? "В медиатеке" : "По названию"))
                    .sonarFont(.h2, weight: .bold).foregroundStyle(Theme.text)
                    .padding(.top, Sp.s5).accessibilityAddTraits(.isHeader)
            }
        }
    }

    private var topBar: some View {
        HStack(spacing: 12) {
            HStack(spacing: 0) {
                Menu {
                    Picker("Сервис", selection: $source) {
                        ForEach(SourceFilter.allCases, id: \.self) { Text($0.rawValue).tag($0) }
                    }
                } label: {
                    SonarIcon(.sortLines, size: 24)
                        .foregroundStyle(source == .all ? Theme.text : Theme.accent)
                        .frame(width: 52, height: 52)
                        .contentShape(Rectangle())
                }
                .accessibilityLabel("Фильтр по сервису")
                Menu {
                    Picker("Сортировка", selection: $sort) {
                        ForEach(Sort.allCases, id: \.self) { Text($0.rawValue).tag($0) }
                    }
                } label: {
                    SonarIcon(.sortArrows, size: 24)
                        .foregroundStyle(Theme.text)
                        .frame(width: 52, height: 52)
                        .contentShape(Rectangle())
                }
                .accessibilityLabel("Сортировка")
            }
            .background(Theme.raised.opacity(0.92), in: Capsule())
            Spacer()
            CircleButton(icon: searching ? .close : .search, label: "Поиск в медиатеке") {
                searching.toggle()
                if searching { searchFocused = true } else { query = "" }
            }
            createMenu
        }
    }

    private var searchField: some View {
        HStack(spacing: 10) {
            SonarIcon(.search, size: 20).foregroundStyle(Theme.textSecondary)
            TextField("Найти в медиатеке", text: $query)
                .focused($searchFocused)
                .onChange(of: searchFocused) { _, active in
                    if VisualBeta.enabled && active { searching = true }
                }
                .autocorrectionDisabled()
                .textInputAutocapitalization(.never)
                .foregroundStyle(Theme.text)
            if VisualBeta.enabled && searching {
                Button {
                    query = ""
                    searchFocused = false
                    searching = false
                } label: {
                    SonarIcon(.close, size: 18).foregroundStyle(Theme.textSecondary)
                        .frame(width: 44, height: 44).contentShape(Rectangle())
                }.accessibilityLabel(t("Закрыть"))
            }
        }
        .padding(.leading, VisualBeta.enabled ? 14 : 18)
        .padding(.trailing, VisualBeta.enabled ? Sp.s1 : 18)
        .frame(height: VisualBeta.enabled ? 46 : 48)
        .background(Theme.raised.opacity(0.92), in: RoundedRectangle(cornerRadius: VisualBeta.enabled ? 14 : 24))
    }

    /// Крупные вкладки, невыбранные приглушены; выбранная подъезжает в поле зрения.
    private var tabs: some View {
        ScrollViewReader { proxy in
            ScrollView(.horizontal) {
                HStack(spacing: VisualBeta.enabled ? Sp.s4 : 22) {
                    ForEach(shelves) { item in
                        Button {
                            section = item
                            withAnimation(Motion.spring) { proxy.scrollTo(item, anchor: .center) }
                        } label: {
                            Text(item.rawValue)
                                .sonarFont(VisualBeta.enabled ? .body : .display, weight: .semibold)
                                .frame(minHeight: VisualBeta.enabled ? 44 : nil)
                                .foregroundStyle(section == item ? (VisualBeta.enabled ? VisualBeta.accent : Theme.text) : VisualBeta.enabled ? Theme.textSecondary : Theme.textTertiary.opacity(0.55))
                                .scaleEffect(section == item ? 1 : 0.97, anchor: .bottomLeading)
                        }
                        .buttonStyle(.plain)
                        .id(item)
                    }
                }
                .padding(.horizontal, Sp.gutter)
            }
            .scrollIndicators(.hidden)
        }
    }

    /// Вкладки: в офлайне — без альбомов и исполнителей.
    private var shelves: [Shelf] {
        offline.isOn ? [.all, .playlists] : Shelf.allCases
    }

    /// Подпись числа треков: в офлайне — «12 из 40 · офлайн».
    private func countLine(_ list: [Track]) -> String {
        offline.isOn ? OfflineFilter.countText(available: offline.filter.count(list), total: list.count) : tracksCount(list.count)
    }

    // MARK: - Сетка

    private func matches(_ text: String) -> Bool {
        let q = query.trimmingCharacters(in: .whitespaces)
        return q.isEmpty || text.localizedCaseInsensitiveContains(q)
    }

    /// Плейлисты сервисов: при первом показе, после подключения сервиса (другой набор аккаунтов) и не чаще
    /// раза в 5 минут; потянул вниз — сразу.
    private var remoteShelfOwner: String { RemoteLibraryScope.ownerKey }
    private var visibleRemotePlaylists: [ServicePlaylist] { loadedScope?.isCurrent() == true ? playlists : [] }
    private var visibleRemoteFailures: [ServiceID: String] { loadedScope?.isCurrent() == true ? playlistFailures : [:] }

    private func invalidateRemoteShelf() {
        playlistLoadID = UUID()
        loadingPlaylists = false
        playlists = []
        playlistFailures = [:]
        loadedFor = nil
        loadedScope = nil
        loadedSoundCloudUID = nil
    }

    private func reloadPlaylists(force: Bool) async {
        guard !offline.isOn else { return }
        guard let scope = RemoteLibraryScope.capture(soundCloud: true, yandex: true) else { return }
        let status = await MusicCore.shared.status()
        guard scope.isCurrent() else { return }
        let key = [status.soundCloud, status.yandex, status.youtube].map { $0?.uid ?? $0?.name ?? "-" }.joined(separator: "|")
        guard force || key != loadedFor || scope != loadedScope || Date().timeIntervalSince(loadedAt) > 300,
              force || !loadingPlaylists else { return }
        let scUID = status.soundCloud?.uid
        let canRetain = LibraryServices.sameSoundCloudOwner(oldOwner: loadedScope?.owner, newOwner: scope.owner,
                                                           oldUID: loadedSoundCloudUID, newUID: scUID) && loadedScope == scope
        if !canRetain {
            playlists.removeAll { ServiceRegistry.service(of: $0.ref) == .sc }
            playlistFailures[.sc] = nil
        }
        let previous = playlists
        let loadID = UUID()
        playlistLoadID = loadID
        loadingPlaylists = true
        defer { if playlistLoadID == loadID { loadingPlaylists = false } }
        let snapshot = await MusicCore.shared.myPlaylistsSnapshot()
        let latest = await MusicCore.shared.status()
        guard scope.isCurrent(), playlistLoadID == loadID, status == latest, !offline.isOn else { return }
        withAnimation(Motion.spring) {
            playlists = LibraryServices.mergeSoundCloudSnapshot(fresh: snapshot.playlists, previous: previous,
                                                               failed: snapshot.failures[.sc] != nil,
                                                               sameOwner: canRetain)
            playlistFailures = snapshot.failures
        }
        loadedFor = key
        loadedScope = scope
        loadedSoundCloudUID = scUID
        loadedAt = Date()
    }

    /// Долгое нажатие на свой плейлист: переименовать (только владелец совместного) и ⊕ «Сделать копию».
    @ViewBuilder
    private func ownMenu(_ playlist: SonarPlaylist) -> some View {
        let owner = ListeningSession.current
        Button(t("Переместить в папку")) {
            guard owner == .current, store.playlist(playlist.id)?.createdAt == playlist.createdAt else { return }
            folderSheet = .init(owner: owner, moving: .playlist(playlist.id))
        }
        if playlist.owned(by: AccountStore.shared.user?.username) {
            Button(t("Переименовать")) {
                nameDraft = playlist.name
                renameTarget = playlist
            }
        }
        if let plan = store.importUndo(playlist.id) {
            Button(t("Отменить импорт"), role: .destructive) { undoImport = plan }
        }
        if !playlist.tracks.isEmpty {
            Button(t("Сделать копию")) {
                SaveToMine.save(name: playlist.name, tracks: playlist.tracks, router: router) { id in
                    router.push(.sonarPlaylist(id: id), on: .library, chrome: chrome)
                }
            }
        }
    }

    /// Свои плейлисты: во «Все» — без скрытых. Фильтр сервиса — по происхождению (перенесённые) или по
    /// трекам (смешанный показывается, если в нём есть треки сервиса).
    private var ownPlaylists: [SonarPlaylist] {
        let list = store.playlists.filter(keepsOwn)
        return sort == .title ? list.sorted { $0.name.localizedCompare($1.name) == .orderedAscending } : list
    }

    /// Умные плейлисты: только без фильтра сервиса (треки в них считаются по правилам).
    private var smartPlaylists: [SmartPlaylistDef] {
        guard source == .all, !offline.isOn else { return [] }
        let list = smart.lists.filter { matches($0.name) }
        return sort == .title ? list.sorted { $0.name.localizedCompare($1.name) == .orderedAscending } : list
    }

    private func keepsOwn(_ playlist: SonarPlaylist) -> Bool {
        if section != .playlists, playlist.hidden { return false }
        // офлайн: плейлист без единого трека на телефоне скрыт
        if offline.isOn, offline.filter.count(playlist.tracks) == 0 { return false }
        guard matches(playlist.name) else { return false }
        if source == .all { return true }
        if let origin = playlist.sourceRef, source.keeps(origin) { return true }
        return playlist.tracks.contains { source.keeps($0.ref) }
    }

    /// Альбомы: сохранённые («Сохранить в медиатеку»), затем из Любимых — по ref альбома, обложка от первого трека.
    private var albums: [LibraryAlbum] {
        var seen = Set<String>()
        var out: [LibraryAlbum] = []
        for saved in store.albums where source.keeps(saved.album.ref) {
            let album = saved.album
            guard !seen.contains(album.ref), matches(album.title) || matches(album.artist) else { continue }
            seen.insert(album.ref)
            out.append(LibraryAlbum(ref: album.ref, title: album.title, artist: album.artist, cover: album.coverURL))
        }
        for track in library.liked where source.keeps(track.ref) {
            guard let album = track.album, !seen.contains(album.ref), matches(album.title) || matches(track.artist) else { continue }
            seen.insert(album.ref)
            out.append(LibraryAlbum(ref: album.ref, title: album.title, artist: track.artist, cover: track.coverURL))
        }
        return sort == .title ? out.sorted { $0.title.localizedCompare($1.title) == .orderedAscending } : out
    }

    /// Артисты: с подпиской — первыми, затем из Любимых (чаще встречаются — выше).
    private var artists: [LibraryArtist] {
        let followed = store.artists
            .filter { source.keeps($0.artist.ref) && matches($0.artist.name) }
            .map { LibraryArtist(ref: $0.artist.ref, name: $0.artist.name, avatar: $0.artist.avatarURL, cover: nil, count: 0, followed: true) }
        let followedRefs = Set(followed.map(\.ref))
        let sortedFollowed = sort == .title
            ? followed.sorted { $0.name.localizedCompare($1.name) == .orderedAscending }
            : followed
        return sortedFollowed + likedArtists.filter { !followedRefs.contains($0.ref) }
    }

    private var likedArtists: [LibraryArtist] {
        var order: [String] = []
        var info: [String: LibraryArtist] = [:]
        for track in library.liked where source.keeps(track.ref) {
            for artist in track.artists where matches(artist.name) {
                if var known = info[artist.ref] {
                    known.count += 1
                    if known.avatar == nil { known.avatar = artist.avatarURL }
                    info[artist.ref] = known
                } else {
                    order.append(artist.ref)
                    info[artist.ref] = LibraryArtist(ref: artist.ref, name: artist.name, avatar: artist.avatarURL, cover: track.coverURL, count: 1)
                }
            }
        }
        let list = order.compactMap { info[$0] }
        return sort == .title
            ? list.sorted { $0.name.localizedCompare($1.name) == .orderedAscending }
            : list.sorted { $0.count > $1.count }
    }

    @ViewBuilder
    private var grid: some View {
        LazyVGrid(columns: columns, alignment: .leading, spacing: VisualBeta.enabled ? Sp.s4 : 22) {
            if section == .all || section == .playlists {
                if (!VisualBeta.enabled || searching), matches("Любимые") {
                    LibraryTile(title: "Любимые", subtitle: countLine(library.liked), icon: .heart) {
                        router.push(.liked, on: .library, chrome: chrome)
                    }
                    .cascade(0)
                }
                // «Скачанное» (IOS_COMPACT Э7): скачан хоть один трек — сразу под Любимыми, коллажем; иначе пункта нет
                if (!VisualBeta.enabled || searching), !downloads.downloaded.isEmpty, matches(t("Скачанное")) {
                    LibraryTile(title: t("Скачанное"), subtitle: tracksCount(downloads.downloaded.count),
                                covers: Covers.collage(downloads.downloaded)) {
                        router.push(.downloaded, on: .library, chrome: chrome)
                    }
                    .cascade(1)
                }
                if section == .playlists, matches(t("Папки")) {
                    LibraryTile(title: t("Папки"), subtitle: t("Все плейлисты"), icon: .library) {
                        folderSheet = .init(owner: .current, moving: nil)
                    }
                }
                let own = ownPlaylists
                ForEach(Array(own.enumerated()), id: \.element.id) { index, playlist in
                    LibraryTile(title: playlist.name,
                                subtitle: playlist.hidden ? countLine(playlist.tracks) + " · " + t("скрыт") : countLine(playlist.tracks),
                                covers: playlist.covers) {
                        router.push(.sonarPlaylist(id: playlist.id), on: .library, chrome: chrome)
                    }
                    .contextMenu { ownMenu(playlist) }
                }
                let smartLists = smartPlaylists
                ForEach(Array(smartLists.enumerated()), id: \.element.id) { index, list in
                    LibraryTile(title: list.name,
                                subtitle: list.parsed == nil ? t("Правила не читаются") : t("Умный плейлист"),
                                icon: .sliders) {
                        router.push(.smartPlaylist(id: list.id), on: .library, chrome: chrome)
                    }
                }
            }
            if section == .all || section == .albums, !offline.isOn {
                ForEach(Array(albums.prefix(section == .all ? 6 : 200).enumerated()), id: \.element.ref) { index, album in
                    LibraryTile(title: album.title, subtitle: album.artist, cover: album.cover) {
                        router.push(.album(ref: album.ref, title: album.title), on: .library, chrome: chrome)
                    }
                }
            }
            if section == .all || section == .artists, !offline.isOn {
                ForEach(Array(artists.prefix(section == .all ? 6 : 200).enumerated()), id: \.element.ref) { index, artist in
                    LibraryTile(title: artist.name,
                                subtitle: artist.followed ? t("Вы подписаны") : tracksCount(artist.count) + " в Любимых",
                                cover: artist.avatar ?? artist.cover, round: true) {
                        router.push(.artist(ref: artist.ref, name: artist.name), on: .library, chrome: chrome)
                    }
                }
            }
        }
        if isEmpty {
            HintCard(icon: section == .artists ? .user : .album, text: emptyText)
                .padding(.top, 8)
        }
    }

    private var isEmpty: Bool {
        switch section {
        case .albums: albums.isEmpty
        case .artists: artists.isEmpty
        default: false
        }
    }

    private var emptyText: String {
        if !query.isEmpty { return "Ничего не нашлось" }
        return section == .artists
            ? t("Здесь появятся артисты из Любимых и те, на кого ты подписан")
            : t("Здесь появятся сохранённые альбомы и альбомы треков из Любимых")
    }
}

/// Сервис для листа входа из Медиатеки.
struct ServiceSheetItem: Identifiable {
    let id: ServiceID
}

struct LibraryAlbum: Hashable {
    let ref: String
    let title: String
    let artist: String
    let cover: String?
}

struct LibraryArtist: Hashable {
    let ref: String
    let name: String
    var avatar: String?
    let cover: String?
    var count: Int
    /// Подписка («Подписаться» на странице артиста), а не из Любимых.
    var followed = false
}

/// Плитка медиатеки: квадрат (обложка или значок на поверхности), название и подпись.
struct LibraryTile: View {
    let title: String
    let subtitle: String
    var icon: IconName?
    var cover: String?
    /// Коллаж своего плейлиста (`PlaylistCollage`) вместо одной обложки.
    var covers: [String]?
    var round = false
    /// Знак сервиса в углу обложки (плейлисты сервисов).
    var badge: ServiceID?
    let action: @MainActor () -> Void

    var body: some View {
        Button(action: action) {
            VStack(alignment: .leading, spacing: 3) {
                Color.clear
                    .aspectRatio(1, contentMode: .fit)
                    .overlay {
                        if let icon {
                            ZStack(alignment: .bottomLeading) {
                                Theme.raised.opacity(0.75)
                                SonarIcon(icon, filled: true, size: 30)
                                    .foregroundStyle(Theme.text)
                                    .padding(18)
                            }
                        } else if VisualBeta.enabled, let first = covers?.first {
                            CoverImage(url: first, cornerRadius: 0)
                        } else if let covers {
                            PlaylistCollage(covers: covers, cornerRadius: 0)
                        } else {
                            CoverImage(url: cover, cornerRadius: 0)
                        }
                    }
                    .clipShape(round ? AnyShape(Circle()) : AnyShape(RoundedRectangle(cornerRadius: VisualBeta.enabled ? 10 : 20, style: .continuous)))
                    .overlay(alignment: .bottomTrailing) {
                        if let badge { ServiceBadge(id: badge).padding(10) }
                    }
                    .padding(.bottom, VisualBeta.enabled ? Sp.s1 : 9)
                Text(title)
                    .sonarFont(VisualBeta.enabled ? .small : .body, weight: .medium)
                    .foregroundStyle(Theme.text)
                    .lineLimit(VisualBeta.enabled ? 2 : 1)
                Text(subtitle)
                    .sonarFont(VisualBeta.enabled ? .meta : .small)
                    .foregroundStyle(Theme.textSecondary)
                    .lineLimit(1)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .contentShape(Rectangle())
        }
        .buttonStyle(PressableStyle(scale: 0.96))
    }
}

/// Поиск в локальной медиатеке. Содержимое личного запроса не уходит в поиск каталога.
struct VisualLibraryMatches: View {
    let text: String
    let owner: String
    let dismissKeyboard: () -> Void
    @Environment(LibraryStore.self) private var library
    @Environment(Router.self) private var router
    @Environment(ChromeState.self) private var chrome
    @Environment(PlaybackEngine.self) private var engine

    private var current: Bool { RemoteLibraryScope.ownerKey == owner && !OfflineFlag.isOn }

    var body: some View {
        if current {
            let key = text.trimmingCharacters(in: .whitespacesAndNewlines)
            let store = PlaylistStore.shared
            let playlists = store.playlists.filter { !$0.hidden && (key.isEmpty || $0.name.localizedCaseInsensitiveContains(key)) }
            let albums = store.albums.map(\.album).filter { key.isEmpty || $0.title.localizedCaseInsensitiveContains(key) || $0.artist.localizedCaseInsensitiveContains(key) }
            let artists = store.artists.map(\.artist).filter { key.isEmpty || $0.name.localizedCaseInsensitiveContains(key) }
            let songs = key.isEmpty ? library.liked : library.liked.filter {
                $0.title.localizedCaseInsensitiveContains(key) || $0.artist.localizedCaseInsensitiveContains(key)
            }
            if playlists.isEmpty && artists.isEmpty && albums.isEmpty && songs.isEmpty {
                HintCard(icon: .search, text: t(key.isEmpty ? "Добавь музыку в медиатеку, чтобы искать её здесь." : "Ничего не нашлось"))
            }
            if !playlists.isEmpty {
                heading("Плейлисты")
                ForEach(playlists, id: \.id) { item in
                    link(item.name, .sonarPlaylist(id: item.id)) {
                        PlaylistCollage(covers: item.covers, cornerRadius: 8)
                    }
                }
            }
            if !artists.isEmpty {
                heading("Исполнители")
                ForEach(artists, id: \.ref) { artist in
                    link(artist.name, .artist(ref: artist.ref, name: artist.name)) {
                        CoverImage(url: artist.avatarURL, cornerRadius: 22)
                    }
                }
            }
            if !albums.isEmpty {
                heading("Альбомы")
                ForEach(albums, id: \.ref) { album in
                    link(album.title, .album(ref: album.ref, title: album.title)) {
                        CoverImage(url: album.coverURL, cornerRadius: 8)
                    }
                }
            }
            if !songs.isEmpty {
                heading("Любимые")
                ForEach(songs.indices, id: \.self) { i in
                    TrackRow(track: songs[i], playing: engine.current?.ref == songs[i].ref) {
                        guard current else { return }
                        dismissKeyboard()
                        engine.play(songs, at: i, context: t("Медиатека"), tapped: true)
                    }
                }
            }
        }
    }

    private func heading(_ key: String) -> some View {
        Text(t(key)).font(.title3.bold()).foregroundStyle(Theme.text)
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.top, Sp.s3).accessibilityAddTraits(.isHeader)
    }

    private func link<Art: View>(_ title: String, _ route: Route, @ViewBuilder art: () -> Art) -> some View {
        Button {
            guard current else { return }
            dismissKeyboard()
            router.push(route, on: .search, chrome: chrome)
        } label: {
            HStack(spacing: Sp.s3) {
                art().frame(width: 44, height: 44)
                Text(verbatim: title).font(.body).foregroundStyle(Theme.text).multilineTextAlignment(.leading)
                Spacer()
                SonarIcon(.chevronRight, size: 16).foregroundStyle(Theme.textSecondary)
            }.frame(minHeight: 54).contentShape(Rectangle())
        }.buttonStyle(.plain)
    }
}
