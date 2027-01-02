import SwiftUI
import UIKit

extension SearchHistory {
    static let shared = SearchHistory(defaults: .standard) {
        let account = AccountStore.shared
        let owner = RemoteLibraryScope.ownerKey
        switch account.smartPlaylistScope {
        case let .account(key): return (owner, .account(key))
        case .device: return (owner, account.user == nil ? .guest : .unverified)
        }
    }
}

// Android-порт: android/app/src/main/java/com/folzy/sonar/features/search/ (SearchScreen, SearchLogic, SearchController) — менять в обоих местах.
/// Поиск (`IMG_6767`): поле-капсула, справа круг сервиса (SoundCloud → Яндекс → YouTube Music → Spotify, если
/// подключён) и круг «ссылка из буфера»;
/// чипы Всё · Треки · Альбомы · Артисты · Плейлисты. Пустой запрос — «Недавнее» (история поиска, по
/// одному убирается ✕, «Очистить» — всё). Ссылка SoundCloud / Яндекса — сразу карточка «что за ней».
struct SearchView: View {
    enum Kind: String, CaseIterable, Identifiable {
        case all = "Всё"
        case tracks = "Треки"
        case albums = "Альбомы"
        case artists = "Артисты"
        case playlists = "Плейлисты"
        var id: String { rawValue }
    }

    /// Где искать. Сырые значения SoundCloud, Яндекса и YouTube Music — как у `Service` (настройка
    /// `search.source`; сохранённый убранный `vk` читается как SoundCloud), Spotify — только метаданные: найденный трек сыграет резервный сервис.
    enum Source: String, Sendable {
        case soundcloud
        case yandex
        case youtube
        case spotify

        /// Свой клиент в `MusicCore`; у Spotify — `SpotifyCore`, поэтому nil.
        var service: Service? { Service(rawValue: rawValue) }

        var title: String { service?.title ?? ServiceRegistry.info(.sp).name }

        var id: ServiceID { service?.id ?? .sp }

        /// Deliberate source preference for edition lookup. A Yandex recording always
        /// starts in Yandex, even disconnected (show help, never silently search a guest).
        static func versionInitial(origin: ServiceID?, preferred: Source, available: [Source]) -> Source? {
            if origin == .ym { return .yandex }
            if let own = available.first(where: { $0.id == origin }) { return own }
            if available.contains(preferred) { return preferred }
            return available.first
        }

        func nextVersion(in available: [Source]) -> Source? {
            guard !available.isEmpty else { return nil }
            guard let index = available.firstIndex(of: self) else { return available.first }
            return available[(index + 1) % available.count]
        }

        /// Следующий по кругу (SoundCloud → Яндекс → YouTube Music → Spotify); Spotify — только подключённый.
        func next(spotifyConnected: Bool, yandexConnected: Bool = true) -> Source {
            switch self {
            case .soundcloud: yandexConnected ? .yandex : .youtube
            case .yandex: .youtube
            case .youtube: spotifyConnected ? .spotify : .soundcloud
            case .spotify: .soundcloud
            }
        }
    }

    var body: some View {
        let owner = RemoteLibraryScope.ownerKey
        SearchSession(owner: owner).id(owner)
    }
}

/// Смена сессии сбрасывает весь результат, включая карточку по ссылке и незавершённое «Играть».
/// До обновления дерева SwiftUI поздний ответ проверяет владельца прямо на главном акторе.
private struct SearchSession: View {
    @Environment(\.dynamicTypeSize) private var textSize
    typealias Kind = SearchView.Kind
    typealias Source = SearchView.Source
    let owner: String
    private var ownsSearch: Bool { owner == RemoteLibraryScope.ownerKey && !Task.isCancelled }

    @Environment(PlaybackEngine.self) private var engine
    @Environment(ChromeState.self) private var chrome
    @Environment(Router.self) private var router
    @Environment(OfflineMode.self) private var offline
    @AppStorage("search.source") private var sourceRaw = Service.soundcloud.rawValue
    @State private var query = ""
    @State private var genre: SearchGenre?
    @State private var inLibrary = false
    @State private var libraryText = ""
    @State private var catalogProvider: ExternalCatalogLink.Provider?
    @State private var spotifyAvailable = false
    @State private var versionLookup = false
    @State private var versionSource: Source?
    @State private var versionChoices: [Source] = []
    @State private var versionSetup: UUID?
    @State private var yandexResultEpoch: UUID?
    /// Сеть разрешена только для явного ввода в текущем сеансе. Поднятие сети не отправляет старый текст.
    @State private var onlineRevision: UInt64?
    @State private var kind: Kind = .all
    @State private var tracks: [Track] = []
    @State private var more = SearchResults()
    @State private var link: LinkItem?
    /// «Перенести с подбором» на карточке плейлиста / альбома по ссылке — лист переноса (`ImportScreen`).
    @State private var importRequest: ImportRequest?
    /// «Играть» на карточке ссылки — грузит треки альбома или плейлиста.
    @State private var linkPlay: Task<Void, Never>?
    @State private var error: String?
    @State private var loading = false
    @State private var task: Task<Void, Never>?
    @FocusState private var focused: Bool
    @FocusState private var resultFocus: Bool
    @State private var filters = SearchFilters()
    @State private var localSource = "any"
    @State private var showFilters = false
    @State private var deleting: SavedSearch?
    @State private var pendingSaved: UUID?
    @State private var projected: SearchProjection?
    @State private var filtered: [SearchHit] = []
    @State private var selected: SearchHit.ID?
    @State private var position = ScrollPosition(idType: SearchHit.ID.self)

    // Любимые и недавнее воспроизведение пока относятся к устройству. Для подсказок берём
    // только подтверждённую историю текущего профиля, как на Android.
    private var suggestion: Autocomplete.Suggestion? {
        guard focused, !offline.isOn, onlineRevision == offline.revision, ownsSearch else { return nil }
        let names = Autocomplete.candidates(liked: [], history: history, recent: [])
        return Autocomplete.suggest(names, typed: query)
    }

    private var ordinarySource: Source { Source(rawValue: sourceRaw) ?? .soundcloud }
    private var source: Source { versionLookup ? (versionSource ?? ordinarySource) : ordinarySource }
    private var yandexResultCurrent: Bool {
        yandexResultEpoch == nil || yandexResultEpoch == MusicCore.shared.yandexSessionEpoch()
    }

    /// Значок круга сервиса — знак выбранного сервиса.
    private var sourceIcon: IconName {
        return source.service?.icon ?? .spotify
    }

    private var showingCatalog: Bool { !versionLookup && !localOnly && !isLink && !ServiceLink.containsExternalCatalogAddress(query) && catalogProvider != nil }
    private var sourceTitle: String { !versionLookup ? (catalogProvider?.name ?? source.title) : source.title }
    private var catalogChoices: [Kind] {
        guard let catalogProvider else { return Kind.allCases }
        return CatalogSearchPresentation.kinds(catalogProvider)
    }

    private func chooseCatalog(_ provider: ExternalCatalogLink.Provider) {
        guard ownsSearch, !offline.isOn, !versionLookup else { return }
        onlineRevision = offline.revision
        genre = nil
        catalogProvider = provider
        if !catalogChoices.contains(kind) { kind = .tracks }
        search(immediately: true)
        resetSelection()
    }

    private func chooseNative(_ next: Source) {
        guard ownsSearch, !offline.isOn, !versionLookup else { return }
        onlineRevision = offline.revision
        catalogProvider = nil
        if next != .soundcloud && next != .yandex { genre = nil }
        if sourceRaw == next.rawValue { search(immediately: true) }
        else { sourceRaw = next.rawValue }
        resetSelection()
    }

    private var sourceMenu: some View {
        Menu {
            ForEach([Source.soundcloud, .yandex, .youtube, .spotify].filter { $0 != .spotify || spotifyAvailable || source == .spotify }, id: \.rawValue) { item in
                Button { chooseNative(item) } label: {
                    if catalogProvider == nil && source == item { Label(item.title, systemImage: "checkmark") }
                    else { Text(item.title) }
                }
            }
            Divider()
            ForEach([ExternalCatalogLink.Provider.apple, .deezer, .vk], id: \.rawValue) { provider in
                Button { chooseCatalog(provider) } label: {
                    let label = t(provider.name) + (provider == .apple ? "" : " · " + t(provider == .vk ? CatalogSearchPresentation.fileImport : "Бета"))
                    if catalogProvider == provider { Label(label, systemImage: "checkmark") }
                    else { Text(label) }
                }
            }
        } label: {
            if VisualBeta.enabled {
                HStack(spacing: Sp.s1) {
                    Text(t(sourceTitle)).sonarFont(.small, weight: .semibold).lineLimit(1)
                    SonarIcon(.chevronDown, size: 14)
                }
                .foregroundStyle(VisualBeta.accent)
                .frame(minHeight: 44)
                .contentShape(Rectangle())
            } else {
                Group {
                    if let catalogProvider {
                        Image(CatalogSearchPresentation.asset(catalogProvider)).renderingMode(.template).resizable().scaledToFit().frame(width: 22, height: 22)
                    } else { SonarIcon(sourceIcon, size: 22) }
                }
                    .foregroundStyle(Theme.text)
                    .frame(width: ListenCapsuleMetrics.circleSide, height: ListenCapsuleMetrics.circleSide)
                    .background(Theme.raised.opacity(0.92), in: Circle())
                    .contentShape(Circle())
            }
        }
        .accessibilityLabel("Искать в: \(sourceTitle)")
    }

    private var history: [String] {
        SearchHistory.shared.items(owner: owner)
    }

    private var localOnly: Bool { offline.isOn || (!query.isEmpty && onlineRevision != offline.revision) }

    private var projection: SearchProjection? {
        guard !tracks.isEmpty, link == nil, filters.active || (localOnly && localSource != "any") else { return nil }
        var years: [String: Int] = [:]
        if filters.year != nil {
            for album in more.albums {
                years[album.ref] = album.year ?? album.released.flatMap { Int($0.prefix(4)) }
            }
            for saved in PlaylistStore.shared.albums where years[saved.album.ref] == nil {
                years[saved.album.ref] = saved.album.year
            }
        }
        let cached = filters.offline ? Set(DownloadStore.shared.downloaded.map(\.ref) + WaveCache.shared.tracks.map(\.ref)) : []
        return .init(owner: owner, rows: tracks, filters: filters, source: localOnly ? localSource : nil,
                     years: years, analysisTick: filters.needsAnalysis ? BlendAnalysisHub.shared.tick : 0, downloads: cached)
    }

    private var visibleHits: [SearchHit] {
        guard !inLibrary else { return [] }
        let rows: [SearchHit]
        if let projection { rows = projected == projection ? filtered : [] }
        else { rows = SearchHit.rows(tracks) }
        return rows
    }

    private var activeSource: String { localOnly ? localSource : source.rawValue }

    var body: some View {
        let request = projection
        return page
            .task(id: request) {
                let hits = await request?.run() ?? []
                guard ownsSearch, projection == request else { return }
                filtered = hits
                projected = request
            }
            .sheet(isPresented: $showFilters) {
                SearchFiltersSheet(filters: filters, source: activeSource, localOnly: localOnly,
                                   canSave: !versionLookup && savedRequest.valid && SearchHistory.shared.canSave(owner: owner),
                                   allowedSources: versionLookup ? versionChoices.map(\.rawValue) : nil) { draft, choice, save in
                    guard ownsSearch else { return }
                    filters = draft
                    if localOnly { localSource = choice }
                    else if versionLookup {
                        if let selected = Source(rawValue: choice), versionChoices.contains(selected) {
                            versionSource = selected
                            search(immediately: true)
                        }
                    } else { catalogProvider = nil; sourceRaw = choice }
                    if save { SearchHistory.shared.saveSearch(savedRequest, owner: owner) }
                }
                .presentationDragIndicator(.visible)
                .presentationBackground(Theme.background)
                .presentationCornerRadius(30)
            }
            .confirmationDialog(t("Удалить сохранённый поиск"), isPresented: Binding(
                get: { deleting != nil }, set: { if !$0 { deleting = nil } }
            ), titleVisibility: .visible, presenting: deleting) { entry in
                Button(t("Удалить"), role: .destructive) {
                    SearchHistory.shared.deleteSearch(entry, owner: owner)
                }
                Button(t("Отмена"), role: .cancel) {}
            } message: { entry in Text(entry.query) }
            .onChange(of: query) { resetSelection() }
            .onChange(of: kind) { resetSelection() }
            .onChange(of: filters) { resetSelection() }
            .onChange(of: activeSource) { resetSelection() }
            .onChange(of: offline.revision) { showFilters = false; resetSelection() }
            .onKeyPress(keys: [.upArrow, .downArrow, .return, .space], action: handleKey)
    }

    private var page: some View {
        VStack(spacing: 0) {
            if VisualBeta.enabled {
                VStack(spacing: 0) {
                    HStack(spacing: Sp.s2) {
                        if !focused { VisualPageTitle("Поиск") }
                        else { Spacer(minLength: 0) }
                        if !textSize.isAccessibilitySize && !offline.isOn && !versionLookup && !isLink && !inLibrary { sourceMenu }
                        if !showingCatalog && !isLink && !inLibrary && (!query.isEmpty || genre != nil || offline.isOn || focused) { filtersButton }
                    }
                    if textSize.isAccessibilitySize && !offline.isOn && !versionLookup && !isLink && !inLibrary {
                        sourceMenu.frame(maxWidth: .infinity, alignment: .leading)
                    }
                }.padding(.horizontal, Sp.gutter).padding(.top, Sp.s1)
            }
            HStack(spacing: 12) {
                if inLibrary {
                    HStack(spacing: Sp.s2) {
                        SonarIcon(.search, size: 21).foregroundStyle(Theme.textSecondary)
                        TextField(t("Найти в медиатеке"), text: $libraryText)
                            .focused($focused)
                            .autocorrectionDisabled()
                            .textInputAutocapitalization(.never)
                            .submitLabel(.search)
                            .onSubmit { focused = false }
                        if !libraryText.isEmpty {
                            Button { libraryText = "" } label: {
                                SonarIcon(.close, size: 18).frame(width: 44, height: 44)
                            }.accessibilityLabel(t("Очистить"))
                        }
                    }
                    .foregroundStyle(Theme.text)
                    .padding(.leading, 14).padding(.trailing, Sp.s1)
                    .frame(height: 46)
                    .background(Theme.raised.opacity(0.92), in: RoundedRectangle(cornerRadius: 14))
                } else { field }
                // офлайн: ни сервисов, ни ссылок — поиск только по телефону
                if !offline.isOn {
                    if !versionLookup {
                        if !VisualBeta.enabled { sourceMenu }
                    } else if versionSource != nil {
                        CircleButton(icon: sourceIcon, label: "Искать в: \(source.title)") {
                            if versionLookup {
                                let revision = offline.revision
                                let original = versionSource
                                Task {
                                    let choices = await Self.availableVersionSources()
                                    guard ownsSearch, versionLookup, versionSource == original,
                                          revision == offline.revision, !offline.isOn else { return }
                                    versionChoices = choices
                                    guard let next = source.nextVersion(in: choices) else { return }
                                    versionSource = next
                                    onlineRevision = revision
                                    search(immediately: true)
                                    router.say("Ищу в \(next.title)")
                                }
                            }
                        }
                    }
                    if !VisualBeta.enabled {
                        CircleButton(icon: .link, label: "Вставить ссылку") { pasteLink() }
                    }
                }
            }
            .padding(.horizontal, Sp.gutter)
            .padding(.top, 8)

            if VisualBeta.enabled && !versionLookup && !offline.isOn && !isLink {
                Picker(t("Поиск"), selection: $inLibrary) {
                    Text(t("catalog::Каталог")).tag(false)
                    Text(t("Медиатека")).tag(true)
                }
                .pickerStyle(.segmented)
                .padding(.horizontal, Sp.gutter)
                .padding(.top, Sp.s3)
                .onChange(of: inLibrary) { _, local in
                    if local {
                        libraryText = query
                        pendingSaved = nil
                        enter("", immediately: true)
                        focused = true
                    } else {
                        libraryText = ""
                        focused = true
                    }
                }
            }
            if let genre, !inLibrary {
                HStack(spacing: Sp.s2) {
                    Text(t(genre.rawValue)).sonarFont(.h2, weight: .bold).foregroundStyle(Theme.text)
                        .accessibilityAddTraits(.isHeader)
                    Spacer()
                    Button {
                        enter("", immediately: true)
                        resetSelection()
                    } label: {
                        SonarIcon(.close, size: 18).foregroundStyle(Theme.textSecondary).frame(width: 44, height: 44)
                    }
                    .accessibilityLabel(t("Очистить"))
                }
                .padding(.horizontal, Sp.gutter)
            } else if !inLibrary { suggestionChip }

            // ссылка — одна карточка найденного, без чипов «Всё · Треки · Альбомы» (FIXES Э5б §2.4)
            if VisualBeta.enabled {
                if !inLibrary && !isLink && !query.isEmpty && !localOnly {
                    visualKinds.padding(.horizontal, Sp.gutter).padding(.top, Sp.s1)
                }
            } else if !isLink && (!showingCatalog || !catalogChoices.isEmpty) {
                chips
                    .padding(.top, 14)
                    .transition(.opacity)
            }

            ScrollView {
                LazyVStack(alignment: .leading, spacing: 4) {
                    if versionLookup && !query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && !localOnly {
                        HintCard(icon: .info, text: t("E — метка сервиса о нецензурной лексике. Без неё версия может быть как оригинальной, так и отредактированной.") + " " +
                                 t("Действуют обычные настройки источника."))
                            .padding(.bottom, Sp.s3)
                    }
                    if inLibrary {
                        VisualLibraryMatches(text: libraryText, owner: owner) { focused = false }
                    } else if showingCatalog, catalogProvider == .vk {
                        catalogFileHint
                    } else if genre == nil && query.trimmingCharacters(in: .whitespaces).isEmpty {
                        if VisualBeta.enabled && !offline.isOn && !versionLookup {
                            if focused {
                                historyList
                                savedList
                            }
                            if !focused || history.isEmpty { discovery }
                            if !focused { savedList }
                        } else {
                            savedList
                            historyList
                        }
                    } else if !versionLookup, !localOnly, let external = ExternalCatalogLink.parse(query) {
                        VStack(alignment: .leading, spacing: Sp.s3) {
                            if external.provider != .vk, external.kind == "artist",
                               let parts = URL(string: external.url)?.pathComponents, let id = parts.last, parts.count >= 3 {
                                AppleCatalogSearch(provider: external.provider, artistID: id, storefront: external.provider == .apple ? parts[1] : "us", category: .albums) {
                                    importRequest = ImportRequest(link: $0)
                                }.id(external.url)
                            } else if let source = external.importSourceURL {
                                AccentCapsuleButton(icon: .transfer, title: t("Проверить и перенести")) {
                                    guard ownsSearch, !localOnly else { return }
                                    importRequest = ImportRequest(link: source)
                                }
                            } else {
                                HintCard(icon: .info, text: t(external.provider == .apple ? "Перенести можно только плейлист или альбом" : AppleCatalogImport.unavailable))
                            }
                            if let url = URL(string: external.url) {
                                Link(t("Открыть в {service}", ["service": t(external.provider.name)]), destination: url)
                                    .foregroundStyle(Theme.text)
                            }
                        }.padding(.top, Sp.s3)
                    } else {
                        if showingCatalog, let provider = catalogProvider {
                            AppleCatalogSearch(provider: provider, query: query.trimmingCharacters(in: .whitespacesAndNewlines), category: kind) {
                                guard ownsSearch, !localOnly, catalogProvider == provider else { return }
                                importRequest = ImportRequest(link: $0)
                            }.id(provider.rawValue + ":" + kind.rawValue + ":" + query)
                        } else if (loading && tracks.isEmpty && link == nil) || (projection != nil && projection != projected) {
                            ProgressView().tint(Theme.textSecondary).frame(maxWidth: .infinity).padding(.top, 30)
                        } else if let error {
                            HintCard(icon: .info, text: error).padding(.top, 10)
                            if genre != nil {
                                SecondaryButton(title: t("Повторить")) { search(immediately: true) }
                            } else if versionLookup, SearchSeed.isVersionText(query) {
                                SecondaryButton(title: t("Повторить")) { retryVersionLookup() }
                                    .disabled(offline.isOn)
                            }
                        } else if let link {
                            LinkCard(item: link, open: { open(link) }, play: { play(link) },
                                     transfer: {
                                         guard ownsSearch, yandexResultCurrent, !offline.isOn, onlineRevision == offline.revision else { return }
                                         importRequest = ImportRequest(link: $0)
                                     })
                                .padding(.top, 6)
                        } else if genre != nil {
                            let hits = visibleHits
                            trackList(hits)
                            if hits.isEmpty { nothing }
                        } else {
                            results
                        }
                    }
                }
                .padding(.horizontal, Sp.gutter)
                .padding(.top, 10)
                .padding(.bottom, BottomChrome.rootListInset)
                .scrollTargetLayout()
            }
            .scrollIndicators(.hidden)
            .scrollPosition($position)
            .focusable()
            .focused($resultFocus)
            .scrollDismissesKeyboard(.immediately)
            .onScrollGeometryChange(for: CGFloat.self) { $0.contentOffset.y + $0.contentInsets.top } action: { _, offset in
                if chrome.tab == .search { chrome.scrolled(to: offset) }
            }
        }
        .pageBackground()
        // «Искать вручную» из переноса по ссылке: запрос приходит снаружи, ищем сразу
        .onChange(of: router.searchSeed, initial: true) { _, seed in
            guard let seed, ownsSearch, let text = router.takeSearch(seed) else { return }
            inLibrary = false
            libraryText = ""
            if seed.versionLookup { beginVersionLookup(seed, text: text) }
            else {
                clearVersionLookup()
                catalogProvider = nil
                enter(text, immediately: true)
            }
        }
        .importSheet($importRequest)
        .task { spotifyAvailable = await SpotifyCore.shared.account != nil }
        .onChange(of: sourceRaw) {
            if !versionLookup {
                if source != .soundcloud && source != .yandex { genre = nil }
                search(immediately: true)
            }
        }
        .onChange(of: kind) { search(immediately: true) }
        .onChange(of: offline.revision) {
            genre = nil
            inLibrary = false
            libraryText = ""
            if versionLookup { clearVersionLookup(); query = "" }
            if offline.isOn { catalogProvider = nil; kind = .all }
            search(immediately: true)
        }
        .onReceive(NotificationCenter.default.publisher(for: .servicesChanged)) { _ in
            Task { @MainActor in
                guard ownsSearch else { return }
                spotifyAvailable = await SpotifyCore.shared.account != nil
                if !yandexResultCurrent {
                    // Provider changed after results were displayed. Require an explicit
                    // new search/source selection before anything can play.
                    task?.cancel()
                    linkPlay?.cancel()
                    tracks = []
                    more = SearchResults()
                    link = nil
                    loading = false
                    selected = nil
                    error = t("Повтори поиск")
                }
                if versionLookup, versionSetup == nil {
                    let oldSource = versionSource
                    let revision = offline.revision
                    let oldQuery = query
                    let available = await Self.availableVersionSources()
                    guard ownsSearch, versionLookup, versionSetup == nil, revision == offline.revision,
                          versionSource == oldSource, query == oldQuery else { return }
                    versionChoices = available
                    if versionSource == nil, !available.isEmpty {
                        versionSource = Source.versionInitial(origin: nil, preferred: ordinarySource, available: available)
                        error = t("Повтори поиск")
                    }
                }
            }
        }
        .animation(Motion.spring, value: offline.isOn)
        .animation(Motion.quick, value: suggestion?.full)
        .animation(Motion.spring, value: loading)
        .animation(Motion.spring, value: kind)
        .animation(Motion.spring, value: history)
    }

    // MARK: - Поле и чипы

    private var field: some View {
        HStack(spacing: 12) {
            SonarIcon(.search, size: 22).foregroundStyle(Theme.text)
            TextField(t("Поиск"), text: Binding(get: { query }, set: { enter($0) }))
                .sonarFont(.body)
                .foregroundStyle(Theme.text)
                .focused($focused)
                .submitLabel(.search)
                .autocorrectionDisabled()
                .textInputAutocapitalization(.never)
                .onSubmit {
                    remember(query)
                    enter(query, immediately: true)
                }
            if !query.isEmpty {
                Button {
                    enter("")
                    focused = true
                } label: {
                    SonarIcon(.close, size: 18)
                        .foregroundStyle(Theme.textSecondary)
                        .frame(width: VisualBeta.enabled ? 44 : 28, height: VisualBeta.enabled ? 44 : 28).contentShape(Rectangle())
                }
                .buttonStyle(PressableStyle(scale: 0.85))
                .accessibilityLabel(t("Очистить поиск"))
                .transition(.scale.combined(with: .opacity))
            }
            if VisualBeta.enabled && !offline.isOn {
                Button { pasteLink() } label: {
                    SonarIcon(.link, size: 20).foregroundStyle(Theme.textSecondary)
                        .frame(width: 44, height: 44).contentShape(Rectangle())
                }.accessibilityLabel(t("Вставить ссылку"))
            }
        }
        .padding(.leading, VisualBeta.enabled ? 14 : 20)
        .padding(.trailing, VisualBeta.enabled ? 4 : 20)
        .frame(height: VisualBeta.enabled ? 46 : 52)
        .background(Theme.raised.opacity(0.92), in: RoundedRectangle(cornerRadius: VisualBeta.enabled ? 14 : 26))
        .animation(Motion.quick, value: query.isEmpty)
    }

    /// Чип «Onda Andar ↗» под полем: набранное — обычным, дописываемое — бледным; тап — принять и сразу искать.
    /// Серого хвоста внутри TextField нет (на iPhone его не сделать ровно).
    @ViewBuilder
    private var suggestionChip: some View {
        if let suggestion {
            Button {
                accept(suggestion)
            } label: {
                HStack(spacing: 8) {
                    (suggestion.relayout
                        ? Text(suggestion.full).foregroundStyle(Theme.text)
                        : Text(query).foregroundStyle(Theme.text) + Text(suggestion.tail).foregroundStyle(Theme.textSecondary))
                        .lineLimit(1)
                        .truncationMode(.head)
                    SonarIcon(.arrowRight, size: 18).foregroundStyle(Theme.textSecondary)
                }
                .sonarFont(.body, weight: .medium)
                .padding(.horizontal, 16)
                .frame(height: 36)
                .background(Theme.raised.opacity(0.7), in: Capsule())
                .frame(minHeight: 44)
                .contentShape(Rectangle())
            }
            .buttonStyle(PressableStyle(scale: 0.95))
            .accessibilityLabel(t("Дописать: {text}", ["text": suggestion.full]))
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.horizontal, Sp.gutter)
            .padding(.top, 10)
            .transition(.opacity.combined(with: .move(edge: .top)))
        }
    }

    /// Принять подсказку: в поле — кандидат целиком (при другой раскладке — вместо набранного), искать сразу.
    private func accept(_ suggestion: Autocomplete.Suggestion) {
        guard suggestion == self.suggestion else { return }
        enter(suggestion.full, immediately: true)
    }

    private var filtersButton: some View {
        CircleButton(icon: .filter, size: 44, filled: filters.active || (localOnly && localSource != "any"),
                     label: t("Фильтры поиска")) {
            focused = false
            showFilters = true
        }
        .accessibilityAddTraits(filters.active ? .isSelected : [])
    }

    private var visualKinds: some View {
        ScrollView(.horizontal) {
            HStack(spacing: Sp.s3) {
                ForEach(showingCatalog ? catalogChoices : Kind.allCases) { item in
                    Button { kind = item } label: {
                        Text(t(item == .all ? "поиск::Всё" : item.rawValue))
                            .sonarFont(.body, weight: kind == item ? .bold : .regular)
                            .foregroundStyle(kind == item ? VisualBeta.accent : Theme.textSecondary)
                            .frame(minWidth: 44, minHeight: 44)
                            .overlay(alignment: .bottom) {
                                if kind == item { Capsule().fill(VisualBeta.accent).frame(height: 2) }
                            }
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(PressableStyle())
                    .accessibilityAddTraits(kind == item ? .isSelected : [])
                }
            }
        }
        .scrollIndicators(.hidden)
    }

    private var chips: some View {
        ScrollView(.horizontal) {
            HStack(spacing: 10) {
                if !showingCatalog {
                    filtersButton
                }
                ForEach(localOnly ? [] : showingCatalog ? catalogChoices : Kind.allCases) { item in
                    Button {
                        kind = item
                    } label: {
                        Text(item.rawValue)
                            .sonarFont(.body, weight: .medium)
                            .foregroundStyle(kind == item ? Theme.background : Theme.text)
                            .padding(.horizontal, 20)
                            .frame(height: 40)
                            .background {
                                if kind == item {
                                    Capsule().fill(Theme.text)
                                } else {
                                    Capsule().strokeBorder(Theme.text.opacity(0.18), lineWidth: 1.2)
                                }
                            }
                    }
                    .buttonStyle(PressableStyle(scale: 0.94))
                }
            }
            .padding(.horizontal, Sp.gutter)
        }
        .scrollIndicators(.hidden)
    }

    private var catalogFileHint: some View {
        VStack(alignment: .leading, spacing: Sp.s3) {
            HintCard(icon: .info, text: t(CatalogSearchPresentation.fileOnly))
            Button {
                guard ownsSearch, !offline.isOn else { return }
                importRequest = ImportRequest(link: nil)
            } label: {
                HStack(spacing: 12) {
                    SonarIcon(.transfer, size: 22).foregroundStyle(Theme.textSecondary)
                    Text(t("Выбрать файл плейлиста")).sonarFont(.body).foregroundStyle(Theme.text)
                    Spacer(minLength: 8)
                    SonarIcon(.chevronRight, size: 18).foregroundStyle(Theme.textSecondary)
                }.frame(minHeight: 44).contentShape(Rectangle())
            }.buttonStyle(PressableStyle(scale: 0.98))
        }
    }

    private var savedRequest: SavedSearch {
        SavedSearch(query: query.trimmingCharacters(in: .whitespacesAndNewlines), source: activeSource,
                    kind: kind.stored, filters: filters, localOnly: localOnly)
    }

    @ViewBuilder private var savedList: some View {
        let entries = SearchHistory.shared.saved(owner: owner)
        if !entries.isEmpty {
            SystemSection(title: t("Сохранённые поиски")) {
                ForEach(entries, id: \.self) { entry in
                    HStack(spacing: 0) {
                        SystemButtonRow(icon: .search, title: entry.query, subtitle: entry.detail) {
                            openSaved(entry)
                        }
                        Button { deleting = entry } label: {
                            SonarIcon(.trash, size: 18).foregroundStyle(Theme.textSecondary).frame(width: 44, height: 44)
                        }
                        .accessibilityLabel(t("Удалить сохранённый поиск"))
                        .accessibilityValue(entry.query)
                    }
                }
            }
        }
    }

    private func openSaved(_ entry: SavedSearch) {
        let revision = offline.revision
        let ticket = UUID()
        pendingSaved = ticket
        Task {
            defer { if pendingSaved == ticket { pendingSaved = nil } }
            let local = offline.isOn || entry.localOnly
            let connected = local || entry.source != "spotify" ? true : await SpotifyCore.shared.account != nil
            guard ownsSearch, query.isEmpty, pendingSaved == ticket, offline.revision == revision,
                  SearchHistory.shared.saved(owner: owner).contains(entry) else { return }
            guard connected else { router.say(t("Сервис не подключён")); return }
            focused = false
            filters = entry.filters
            if local { localSource = entry.source }
            else { catalogProvider = nil; sourceRaw = entry.source }
            kind = local ? .all : Kind.allCases.first { $0.stored == entry.kind } ?? .all
            onlineRevision = local ? nil : revision
            query = entry.query
            search(immediately: true)
        }
    }

    private var discovery: some View {
        let genres = SearchGenre.allCases
        return VStack(alignment: .leading, spacing: Sp.s3) {
            Text(t("Жанр")).sonarFont(.h2, weight: .bold).foregroundStyle(Theme.text)
                .accessibilityAddTraits(.isHeader)
            if catalogProvider != nil || (source != .soundcloud && source != .yandex) {
                Text(t("Для поиска по жанру выбери SoundCloud или Яндекс Музыку."))
                    .font(.subheadline).foregroundStyle(Theme.textSecondary)
                ForEach([Source.soundcloud, .yandex], id: \.rawValue) { item in
                    SystemButtonRow(icon: item.service?.icon ?? .search, title: item.title) { chooseNative(item) }
                }
            } else {
                genreTiles(genres)
            }
        }
        .padding(.top, focused && !history.isEmpty ? Sp.s4 : Sp.s1)
    }

    private func genreTiles(_ genres: [SearchGenre]) -> some View {
        LazyVGrid(columns: [GridItem(.adaptive(minimum: textSize.isAccessibilitySize ? 245 : 142), spacing: Sp.s3)], spacing: Sp.s3) {
            ForEach(genres.indices, id: \.self) { index in
                let name = t(genres[index].rawValue)
                Button {
                    guard ownsSearch, !offline.isOn else { return }
                    focused = false
                    resetSelection()
                    query = ""
                    genre = genres[index]
                    onlineRevision = offline.revision
                    search(immediately: true)
                } label: {
                    VisualGenreLabel(name: name, index: index)
                }
                .buttonStyle(PressableStyle())
                .accessibilityHint(t("Поиск"))
            }
        }
    }

    // MARK: - История

    @ViewBuilder
    private var historyList: some View {
        if history.isEmpty {
            if !VisualBeta.enabled || offline.isOn || versionLookup {
            HintCard(icon: offline.isOn ? .cloudOff : .search,
                     text: offline.isOn ? t("В офлайне ищем только среди скачанного и локального.")
                         : "Ищи треки, альбомы и артистов SoundCloud и Яндекс Музыки — или вставь ссылку")
                .padding(.top, 6)
            }
        } else {
            HStack {
                Text("Недавнее")
                    .sonarFont(VisualBeta.enabled ? .sub : .small, weight: VisualBeta.enabled ? .bold : .regular)
                    .foregroundStyle(VisualBeta.enabled ? Theme.text : Theme.textSecondary)
                Spacer()
                Button("Очистить") { if ownsSearch { SearchHistory.shared.clear(owner: owner) } }
                    .sonarFont(.small)
                    .foregroundStyle(Theme.textSecondary)
            }
            .padding(.bottom, 4)
            ForEach(Array(history.enumerated()), id: \.element) { index, item in
                HStack(spacing: 18) {
                    SonarIcon(.history, size: 24).foregroundStyle(Theme.textSecondary)
                    Text(item)
                        .sonarFont(.body)
                        .foregroundStyle(Theme.text)
                        .lineLimit(1)
                    Spacer(minLength: 8)
                    Button {
                        forget(item)
                    } label: {
                        SonarIcon(.close, size: 22)
                            .foregroundStyle(Theme.textSecondary)
                            .frame(width: VisualBeta.enabled ? 44 : 36, height: 44)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(PressableStyle(scale: 0.85))
                    .accessibilityLabel("Убрать из истории")
                }
                .frame(height: 52)
                .contentShape(Rectangle())
                .onTapGesture {
                    Haptics.tap()
                    enter(item)
                    focused = false
                    remember(item)
                }
                .transition(.move(edge: .leading).combined(with: .opacity))
            }
        }
    }

    private func remember(_ text: String) {
        guard ownsSearch else { return }
        SearchHistory.shared.remember(text, owner: owner)
    }

    private func forget(_ item: String) {
        guard ownsSearch else { return }
        SearchHistory.shared.forget(item, owner: owner)
    }

    // MARK: - Выдача

    @ViewBuilder
    private var results: some View {
        let hits = visibleHits
        switch kind {
        case .all:
            trackList(Array(hits.prefix(5)))
            if hits.isEmpty, !tracks.isEmpty { nothing }
            if !more.artists.isEmpty { artistsRow }
            if !more.albums.isEmpty { albumsRow(more.albums, title: "Альбомы") }
            if !more.playlists.isEmpty { playlistsRow }
            if hits.count > 5 {
                sectionTitle("Ещё треки")
                trackList(Array(hits.dropFirst(5)))
            }
            if tracks.isEmpty, more.artists.isEmpty, more.albums.isEmpty, more.playlists.isEmpty, !loading {
                nothing
            }
        case .tracks:
            trackList(hits)
            if hits.isEmpty, !loading { nothing }
        case .albums:
            gridOf(more.albums.map { ($0.ref, $0.title, $0.artist, $0.coverURL, false) }) { ref, title in
                router.push(.album(ref: ref, title: title), on: .search, chrome: chrome)
            }
        case .artists:
            gridOf(more.artists.map { ($0.ref, $0.name, "Исполнитель", $0.avatarURL, true) }) { ref, name in
                router.push(.artist(ref: ref, name: name), on: .search, chrome: chrome)
            }
        case .playlists:
            gridOf(more.playlists.map { ($0.ref, $0.title, $0.owner, $0.coverURL, false) }) { ref, _ in
                if let playlist = more.playlists.first(where: { $0.ref == ref }) {
                    router.push(.playlist(playlist), on: .search, chrome: chrome)
                }
            }
        }
    }

    private var nothing: some View {
        Text(!tracks.isEmpty && projection != nil ? t("Нет совпадений с фильтрами") :
            (localOnly ? t("В офлайне ищем только среди скачанного и локального.") : t("Ничего не нашлось")))
            .sonarFont(.small)
            .foregroundStyle(Theme.textSecondary)
            .frame(maxWidth: .infinity)
            .padding(.top, 30)
    }

    private func sectionTitle(_ text: String) -> some View {
        Text(text)
            .sonarFont(.sub, weight: .semibold)
            .foregroundStyle(Theme.text)
            .padding(.top, 22)
            .padding(.bottom, 8)
    }

    private func trackList(_ list: [SearchHit]) -> some View {
        let covers = list.map(\.track)
        return ForEach(Array(list.enumerated()), id: \.element.id) { index, hit in
            TrackRow(track: hit.track, playing: engine.current?.ref == hit.track.ref,
                     swipes: !versionLookup || hit.track.available, onMenu: {
                select(hit, menu: true)
            }) {
                select(hit, menu: false)
            }
            .background(Theme.accent.opacity(selected == hit.id ? 0.12 : 0), in: RoundedRectangle(cornerRadius: Sp.s3))
            .accessibilityAddTraits(selected == hit.id ? .isSelected : [])
            .coverPrefetch(covers, from: index)
            .id(hit.id)
        }
    }

    private func select(_ hit: SearchHit, menu: Bool) {
        let current = visibleHits
        guard ownsSearch, yandexResultCurrent, router.trackMenu == nil, let index = current.firstIndex(of: hit) else { return }
        focused = false
        selected = hit.id
        if menu { router.showMenu(hit.track) }
        else {
            guard let selection = SearchSeed.playbackSelection(current.map(\.track), at: index,
                                                               versionLookup: versionLookup) else {
                router.say(t("Трек недоступен"))
                return
            }
            if genre == nil { remember(query) }
            engine.play(selection.tracks, at: selection.at, context: t(genre?.rawValue ?? "Поиск"), tapped: true)
        }
    }

    private func resetSelection() {
        pendingSaved = nil
        selected = nil
        position.scrollTo(edge: .top)
    }

    private func handleKey(_ key: KeyPress) -> KeyPress.Result {
        guard chrome.tab == .search, router.search.isEmpty, !router.playerOpen, router.trackMenu == nil,
              !showFilters, !showingCatalog, link == nil, genre != nil || kind == .all || kind == .tracks, ownsSearch, yandexResultCurrent else { return .ignored }
        let rows = visibleHits
        guard !rows.isEmpty else { return .ignored }
        if key.key == .downArrow || key.key == .upArrow {
            selected = SearchHit.move(selected, in: rows, by: key.key == .downArrow ? 1 : -1)
            focused = false
            resultFocus = true
            if let selected { position.scrollTo(id: selected, anchor: .center) }
            return .handled
        }
        guard !focused, let hit = rows.first(where: { $0.id == selected }) else { return .ignored }
        if key.key == .return, key.modifiers.contains(.option) {
            guard !versionLookup || hit.track.available else { router.say(t("Трек недоступен")); return .handled }
            engine.enqueue(hit.track, next: true)
            router.say(t("Сыграет следующим"))
        } else {
            select(hit, menu: key.key == .space || key.modifiers.contains(.command))
        }
        return .handled
    }

    private var artistsRow: some View {
        VStack(alignment: .leading, spacing: 0) {
            sectionTitle("Артисты")
            ScrollView(.horizontal) {
                HStack(alignment: .top, spacing: 16) {
                    ForEach(more.artists, id: \.ref) { artist in
                        Button {
                            guard ownsSearch else { return }
                            remember(query)
                            router.push(.artist(ref: artist.ref, name: artist.name), on: .search, chrome: chrome)
                        } label: {
                            VStack(spacing: 8) {
                                CoverImage(url: artist.avatarURL, cornerRadius: 60)
                                    .frame(width: 104, height: 104)
                                Text(artist.name)
                                    .sonarFont(.small, weight: .medium)
                                    .foregroundStyle(Theme.text)
                                    .lineLimit(1)
                            }
                            .frame(width: 104)
                        }
                        .buttonStyle(PressableStyle(scale: 0.95))
                    }
                }
            }
            .scrollIndicators(.hidden)
            .scrollClipDisabled()
        }
    }

    private func albumsRow(_ albums: [Album], title: String) -> some View {
        VStack(alignment: .leading, spacing: 0) {
            sectionTitle(title)
            ScrollView(.horizontal) {
                HStack(alignment: .top, spacing: 16) {
                    ForEach(albums, id: \.ref) { album in
                        ReleaseCard(album: album) {
                            guard ownsSearch else { return }
                            remember(query)
                            router.push(.album(ref: album.ref, title: album.title), on: .search, chrome: chrome)
                        }
                    }
                }
            }
            .scrollIndicators(.hidden)
            .scrollClipDisabled()
        }
    }

    private var playlistsRow: some View {
        VStack(alignment: .leading, spacing: 0) {
            sectionTitle("Плейлисты")
            ScrollView(.horizontal) {
                HStack(alignment: .top, spacing: 16) {
                    ForEach(more.playlists, id: \.ref) { playlist in
                        LibraryTile(title: playlist.title, subtitle: playlist.owner, cover: playlist.coverURL, badge: ServiceRegistry.service(of: playlist.ref)) {
                            guard ownsSearch else { return }
                            remember(query)
                            router.push(.playlist(playlist), on: .search, chrome: chrome)
                        }
                        .frame(width: MosaicCard.side)
                    }
                }
            }
            .scrollIndicators(.hidden)
            .scrollClipDisabled()
        }
    }

    @ViewBuilder
    private func gridOf(_ items: [(String, String, String, String?, Bool)], open: @escaping @MainActor (String, String) -> Void) -> some View {
        if items.isEmpty, !loading {
            nothing
        } else {
            LazyVGrid(columns: [GridItem(.flexible(), spacing: 14), GridItem(.flexible(), spacing: 14)], alignment: .leading, spacing: 22) {
                ForEach(Array(items.enumerated()), id: \.element.0) { index, item in
                    LibraryTile(title: item.1, subtitle: item.2, cover: item.3, round: item.4) {
                        guard ownsSearch else { return }
                        remember(query)
                        open(item.0, item.1)
                    }
                }
            }
            .padding(.top, 6)
        }
    }

    // MARK: - Ссылки и запросы

    private func pasteLink() {
        guard let text = UIPasteboard.general.string?.trimmingCharacters(in: .whitespacesAndNewlines), !text.isEmpty else {
            router.say("В буфере обмена нет ссылки")
            return
        }
        guard ServiceLink.looksLikeLink(text) else {
            router.say(t("Это не ссылка на трек, альбом, артиста или плейлист музыкального сервиса"))
            return
        }
        clearVersionLookup()
        enter(text, immediately: true)
        focused = false
    }

    /// В строке поиска ссылка — чипы прячутся, результат — одна карточка.
    private var isLink: Bool {
        ServiceLink.looksLikeLink(query)
    }

    /// «Играть» на карточке ссылки: трек — сразу, альбом, плейлист и исполнитель — их треки с первого.
    private func play(_ item: LinkItem) {
        let revision = offline.revision
        guard ownsSearch, yandexResultCurrent, !offline.isOn, onlineRevision == revision else { return }
        if case let .track(track) = item {
            engine.play([track], at: 0, context: "Поиск")
            return
        }
        // большой плейлист грузится секунды: второй тап не запускает вторую загрузку, новый запрос — отменяет
        guard linkPlay == nil else { return }
        let epoch = MusicCore.shared.soundCloudSessionEpoch()
        linkPlay = Task {
            defer { if ownsSearch { linkPlay = nil } }
            guard ownsSearch, yandexResultCurrent, revision == offline.revision, epoch == MusicCore.shared.soundCloudSessionEpoch() else { return }
            do {
                let list: [Track] = switch item {
                case let .album(album): try await MusicCore.shared.album(album.ref).tracks
                case let .playlist(playlist): try await MusicCore.shared.playlist(playlist.ref).tracks
                case let .artist(artist): try await MusicCore.shared.artist(artist.ref).tracks
                case let .track(track): [track]
                }
                guard ownsSearch, yandexResultCurrent, revision == offline.revision, epoch == MusicCore.shared.soundCloudSessionEpoch() else { return }
                guard !list.isEmpty else { return router.say(t("Здесь нет треков")) }
                engine.play(list, at: 0, context: "Поиск")
            } catch {
                guard ownsSearch, yandexResultCurrent, revision == offline.revision, epoch == MusicCore.shared.soundCloudSessionEpoch() else { return }
                router.say(t(error.localizedDescription))
            }
        }
    }

    private func open(_ item: LinkItem) {
        guard ownsSearch, yandexResultCurrent, !offline.isOn, onlineRevision == offline.revision else { return }
        switch item {
        case let .track(track): engine.play([track], at: 0, context: "Поиск")
        case let .album(album): router.push(.album(ref: album.ref, title: album.title), on: .search, chrome: chrome)
        case let .artist(artist): router.push(.artist(ref: artist.ref, name: artist.name), on: .search, chrome: chrome)
        case let .playlist(playlist): router.push(.playlist(playlist), on: .search, chrome: chrome)
        }
    }

    private static func availableVersionSources() async -> [Source] {
        let status = await MusicCore.shared.status()
        let spotify = await SpotifyCore.shared.account != nil
        let soundCloudStale = await MusicCore.shared.soundCloudNeedsLogin()
        var sources: [Source] = []
        if status.soundCloud?.uid?.isEmpty == false, !soundCloudStale { sources.append(.soundcloud) }
        if status.yandex?.uid != nil { sources.append(.yandex) }
        if status.youtube != nil { sources.append(.youtube) }
        if spotify { sources.append(.spotify) }
        return sources
    }

    private func clearVersionLookup() {
        versionLookup = false
        versionSource = nil
        versionChoices = []
        versionSetup = nil
    }

    private func beginVersionLookup(_ seed: SearchSeed, text: String) {
        clearVersionLookup()
        versionLookup = true
        catalogProvider = nil
        let ticket = UUID()
        versionSetup = ticket
        filters = SearchFilters()
        kind = .tracks
        let revision = offline.revision
        enter(text, immediately: true)
        Task { @MainActor in
            let choices = await Self.availableVersionSources()
            guard ownsSearch, versionLookup, versionSetup == ticket,
                  !offline.isOn, offline.revision == revision else { return }
            versionChoices = choices
            versionSource = Source.versionInitial(origin: seed.versionOrigin, preferred: ordinarySource, available: choices)
            versionSetup = nil
            search(immediately: true)
        }
    }

    private func retryVersionLookup() {
        guard ownsSearch, versionLookup, !offline.isOn else { return }
        if versionSource != nil {
            enter(query, immediately: true)
            return
        }
        let ticket = UUID()
        versionSetup = ticket
        loading = true
        error = nil
        let revision = offline.revision
        Task { @MainActor in
            let choices = await Self.availableVersionSources()
            guard ownsSearch, versionLookup, versionSetup == ticket,
                  !offline.isOn, offline.revision == revision else { return }
            versionChoices = choices
            versionSource = Source.versionInitial(origin: nil, preferred: ordinarySource, available: choices)
            versionSetup = nil
            enter(query, immediately: true)
        }
    }

    /// Запоминаем режим в момент ввода, до следующей перерисовки и отложенной работы.
    private func enter(_ text: String, immediately: Bool = false) {
        guard ownsSearch, immediately || text != query else { return }
        genre = nil
        onlineRevision = offline.isOn ? nil : offline.revision
        if text.isEmpty { clearVersionLookup() }
        query = text
        search(immediately: immediately)
    }

    /// Переключение вкладок и возврат сети не разрешают отправку запроса, введённого офлайн.
    private func search(immediately: Bool) {
        guard ownsSearch else { return }
        task?.cancel()
        linkPlay?.cancel()
        linkPlay = nil
        let text = query.trimmingCharacters(in: .whitespacesAndNewlines)
        tracks = []
        more = SearchResults()
        link = nil
        error = nil
        let requestedGenre = genre
        loading = requestedGenre != nil || !text.isEmpty
        yandexResultEpoch = nil
        guard loading else { return }
        let revision = offline.revision
        let local = offline.isOn || onlineRevision != revision
        if requestedGenre != nil && (local || versionLookup || catalogProvider != nil) {
            genre = nil
            loading = false
            return
        }
        if versionLookup && !SearchSeed.isVersionText(text) {
            loading = false
            error = t("Введи название и исполнителя")
            return
        }
        if versionLookup {
            if versionSetup != nil { return }
            guard versionSource != nil else {
                loading = false
                error = t("Подключи сервис")
                return
            }
        }
        if !versionLookup, !local, ExternalCatalogLink.parse(text) != nil { loading = false; return }
        if !local, ServiceLink.containsExternalCatalogAddress(text) {
            // A malformed/private catalog URL is not a text query and must never be
            // sent to another provider (or stored as a search).
            loading = false
            error = t("Это не ссылка на трек, альбом, артиста или плейлист музыкального сервиса")
            return
        }
        if !versionLookup, !local, !isLink, catalogProvider != nil { loading = false; return }
        let service = source
        let category = kind
        let requestIsVersionLookup = versionLookup
        let wantsMore = category != .tracks
        let epoch = !local && (service == .soundcloud || isLink) ? MusicCore.shared.soundCloudSessionEpoch() : nil
        let yandexLink: Bool
        if case let .ref(ref)? = ServiceLink.parse(text) { yandexLink = ServiceRegistry.service(of: ref) == .ym }
        else { yandexLink = false }
        let yandexEpoch = !local && (service == .yandex || yandexLink) ? MusicCore.shared.yandexSessionEpoch() : nil
        yandexResultEpoch = yandexEpoch
        @MainActor func currentRequest() -> Bool {
            ownsSearch && !Task.isCancelled && revision == offline.revision && service == source && category == kind &&
            requestedGenre == genre && text == query.trimmingCharacters(in: .whitespacesAndNewlines) && requestIsVersionLookup == versionLookup
        }
        @MainActor func current() -> Bool {
            currentRequest() && (epoch == nil || epoch == MusicCore.shared.soundCloudSessionEpoch()) &&
                (yandexEpoch == nil || yandexEpoch == MusicCore.shared.yandexSessionEpoch())
        }
        task = Task {
            // A provider session may become stale while this is still the active request.
            // Suppress its results, but do not leave a permanent loading indicator behind.
            defer { if currentRequest() { loading = false } }
            if !immediately { try? await Task.sleep(for: .milliseconds(local ? 160 : 350)) }
            guard current() else { return }
            if local {
                let downloads = DownloadStore.shared.downloaded, wave = WaveCache.shared.tracks
                let files = DownloadStore.shared.fileSnapshot, cache = WaveCache.shared.fileSnapshot
                let list = await OfflineSearch.background {
                    OfflineSearch.match(downloads + wave, query: text) { files.hasAudio($0) || cache.hasAudio($0) }
                }
                guard current() else { return }
                tracks = list
                return
            }
            do {
                if let requestedGenre {
                    let rows = try await Self.findGenre(requestedGenre, in: service)
                    guard current() else { return }
                    tracks = rows
                    return
                }
                if requestIsVersionLookup {
                    let available = await Self.availableVersionSources()
                    guard current() else { return }
                    versionChoices = available
                    guard available.contains(service) else {
                        self.error = t("Подключи сервис")
                        return
                    }
                }
                if ServiceLink.looksLikeLink(text) {
                    let item = try await MusicCore.shared.resolveLink(text)
                    guard current() else { return }
                    link = item
                    if case let .track(track) = item { tracks = [track] } else { tracks = [] }
                } else {
                    let request = SearchSeed(text: text, owner: owner, offlineRevision: revision)
                    async let found = Self.findTracks(text, in: service)
                    async let extra: SearchResults? = wantsMore ? (try? await Self.findMore(text, in: service)) : nil
                    let list = try await found
                    let rest = await extra
                    guard current(), let ordered = request.results(list, more: rest, owner: RemoteLibraryScope.ownerKey,
                                                                  offlineRevision: offline.revision) else { return }
                    tracks = ordered.tracks
                    more = ordered
                }
            } catch {
                guard current() else { return }
                self.error = t(error.localizedDescription)
            }
        }
    }

    private static func findGenre(_ genre: SearchGenre, in source: Source) async throws -> [Track] {
        guard let service = source.service else { return [] }
        return try await MusicCore.shared.genreTracks(genre, in: service)
    }

    private static func findTracks(_ text: String, in source: Source) async throws -> [Track] {
        if let service = source.service { return try await MusicCore.shared.search(text, in: service) }
        return try await SpotifyCore.shared.search(text)
    }

    private static func findMore(_ text: String, in source: Source) async throws -> SearchResults {
        if let service = source.service { return try await MusicCore.shared.searchMore(text, in: service) }
        return try await SpotifyCore.shared.searchMore(text)
    }
}

/// Что нашлось по ссылке — одна карточка: трек, альбом, плейлист или исполнитель (FIXES Э5б §2.4). Тап по карточке —
/// страница (трек — играет), кнопка справа — «Играть».
private struct LinkCard: View {
    let item: LinkItem
    let open: @MainActor () -> Void
    let play: @MainActor () -> Void
    /// «Перенести с подбором» (плейлист и альбом): ref источника → экран переноса (`ImportScreen`).
    let transfer: @MainActor (String) -> Void

    var body: some View {
        switch item {
        case let .track(track):
            card(cover: track.coverURL, title: track.title, subtitle: t("Трек · {artist}", ["artist": track.artist]))
        case let .album(album):
            card(cover: album.coverURL, title: album.title, subtitle: t("Альбом · {artist}", ["artist": album.artist]),
                 transferRef: album.ref)
        case let .artist(artist):
            card(cover: artist.avatarURL, title: artist.name, subtitle: t("Исполнитель"))
        case let .playlist(playlist):
            card(cover: playlist.coverURL, title: playlist.title, subtitle: t("Плейлист · {owner}", ["owner": playlist.owner]),
                 transferRef: playlist.ref)
        }
    }

    private func card(cover: String?, title: String, subtitle: String, transferRef: String? = nil) -> some View {
        HStack(spacing: Sp.s3) {
            Button(action: open) {
                HStack(spacing: Sp.s3) {
                    CoverImage(url: cover, cornerRadius: 14).frame(width: 64, height: 64)
                    VStack(alignment: .leading, spacing: Sp.s1) {
                        Text(title).sonarFont(.body, weight: .semibold).foregroundStyle(Theme.text).lineLimit(2)
                        Text(subtitle).sonarFont(.small).foregroundStyle(Theme.textSecondary).lineLimit(1)
                    }
                    Spacer(minLength: 0)
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(PressableStyle())
            if let transferRef {
                Button { transfer(transferRef) } label: {
                    SonarIcon(.transfer, size: 20)
                        .foregroundStyle(Theme.text)
                        .frame(width: Ctl.l, height: Ctl.l)
                        .background(Theme.raised, in: Circle())
                }
                .buttonStyle(PressableStyle(scale: 0.92))
                .accessibilityLabel(t("Перенести с подбором"))
            }
            Button(action: play) {
                SonarIcon(.play, filled: true, size: 20)
                    .foregroundStyle(Theme.accentInk)
                    .frame(width: Ctl.l, height: Ctl.l)
                    .background(Theme.accent, in: Circle())
            }
            .buttonStyle(PressableStyle(scale: 0.92))
            .accessibilityLabel(t("Играть"))
        }
        .padding(12)
        .background(Theme.raised.opacity(0.7), in: RoundedRectangle(cornerRadius: 22, style: .continuous))
        .transition(.opacity.combined(with: .scale(scale: 0.98)))
    }
}
