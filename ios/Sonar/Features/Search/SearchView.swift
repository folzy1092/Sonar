import SwiftUI
import UIKit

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

        /// Следующий по кругу (SoundCloud → Яндекс → YouTube Music → Spotify); Spotify — только подключённый.
        func next(spotifyConnected: Bool) -> Source {
            switch self {
            case .soundcloud: .yandex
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
    typealias Kind = SearchView.Kind
    typealias Source = SearchView.Source
    let owner: String
    private var ownsSearch: Bool { owner == RemoteLibraryScope.ownerKey && !Task.isCancelled }

    @Environment(PlaybackEngine.self) private var engine
    @Environment(ChromeState.self) private var chrome
    @Environment(Router.self) private var router
    @Environment(OfflineMode.self) private var offline
    @AppStorage("search.source") private var sourceRaw = Service.soundcloud.rawValue
    @AppStorage("search.history") private var historyRaw = ""
    @State private var query = ""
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
    /// Кандидаты подсказки (`Autocomplete`): собираются при смене Любимых, истории и недавнего, не на каждую букву.
    @State private var candidates: [String] = []
    @State private var candidateRevision = 0
    @State private var completion: (key: HintKey, value: Autocomplete.Suggestion?)?

    private struct HintKey: Equatable, Sendable {
        let query: String
        let revision: Int
    }

    private var hintKey: HintKey { .init(query: focused ? query : "", revision: candidateRevision) }

    /// Подсказка-дописывание под полем — пока поле в фокусе и есть подходящий кандидат.
    private var suggestion: Autocomplete.Suggestion? {
        completion?.key == hintKey ? completion?.value : nil
    }

    /// Что меняет список кандидатов: число и порядок Любимых, история поиска, последний сыгранный трек.
    private var candidatesKey: String {
        let liked = LibraryStore.shared.liked
        return "\(liked.count)|\(liked.first?.ref ?? "")|\(historyRaw)|\(PlayHistory.shared.recent.first?.ref ?? "")"
    }

    private var source: Source { Source(rawValue: sourceRaw) ?? .soundcloud }

    /// Значок круга сервиса — знак выбранного сервиса.
    private var sourceIcon: IconName {
        source.service?.icon ?? .spotify
    }

    private var history: [String] {
        historyRaw.split(separator: "\n").map(String.init)
    }

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 12) {
                field
                // офлайн: ни сервисов, ни ссылок — поиск только по телефону
                if !offline.isOn {
                    CircleButton(icon: sourceIcon, label: "Искать в: \(source.title)") {
                        let revision = offline.revision
                        Task {
                            let connected = await SpotifyCore.shared.account != nil
                            guard ownsSearch, !offline.isOn, offline.revision == revision else { return }
                            onlineRevision = revision
                            sourceRaw = source.next(spotifyConnected: connected).rawValue
                            router.say("Ищу в \(source.title)")
                        }
                    }
                    CircleButton(icon: .link, label: "Вставить ссылку") { pasteLink() }
                }
            }
            .padding(.horizontal, Sp.gutter)
            .padding(.top, 8)

            suggestionChip

            // ссылка — одна карточка найденного, без чипов «Всё · Треки · Альбомы» (FIXES Э5б §2.4)
            if !offline.isOn, !isLink, query.isEmpty || onlineRevision == offline.revision {
                chips
                    .padding(.top, 14)
                    .transition(.opacity)
            }

            ScrollView {
                LazyVStack(alignment: .leading, spacing: 4) {
                    if query.trimmingCharacters(in: .whitespaces).isEmpty {
                        historyList
                    } else if loading, tracks.isEmpty, link == nil {
                        ProgressView().tint(Theme.textSecondary).frame(maxWidth: .infinity).padding(.top, 30)
                    } else if let error {
                        HintCard(icon: .info, text: error).padding(.top, 10)
                    } else if let link {
                        LinkCard(item: link, open: { open(link) }, play: { play(link) },
                                 transfer: {
                                     guard ownsSearch, !offline.isOn, onlineRevision == offline.revision else { return }
                                     importRequest = ImportRequest(link: $0)
                                 })
                            .padding(.top, 6)
                    } else {
                        results
                    }
                }
                .padding(.horizontal, Sp.gutter)
                .padding(.top, 10)
                .padding(.bottom, BottomChrome.rootListInset)
            }
            .scrollIndicators(.hidden)
            .scrollDismissesKeyboard(.immediately)
            .onScrollGeometryChange(for: CGFloat.self) { $0.contentOffset.y + $0.contentInsets.top } action: { _, offset in
                if chrome.tab == .search { chrome.scrolled(to: offset) }
            }
        }
        .pageBackground()
        // «Искать вручную» из переноса по ссылке: запрос приходит снаружи, ищем сразу
        .onChange(of: router.searchSeed, initial: true) { _, seed in
            guard let seed, ownsSearch else { return }
            router.searchSeed = nil
            enter(seed, immediately: true)
        }
        .importSheet($importRequest)
        .onChange(of: sourceRaw) { search(immediately: true) }
        .onChange(of: kind) { search(immediately: true) }
        .onChange(of: offline.revision) {
            if offline.isOn { kind = .all }
            search(immediately: true)
        }
        .animation(Motion.spring, value: offline.isOn)
        .task(id: candidatesKey) {
            let liked = LibraryStore.shared.liked, previous = history, recent = PlayHistory.shared.recent
            let names = await OfflineSearch.background {
                Autocomplete.candidates(liked: liked, history: previous, recent: recent)
            }
            guard ownsSearch else { return }
            candidates = names
            candidateRevision &+= 1
        }
        .task(id: hintKey) {
            let key = hintKey, names = candidates
            guard key.query.count >= Autocomplete.minTyped else { return }
            let answer = await OfflineSearch.background { Autocomplete.suggest(names, typed: key.query) }
            guard ownsSearch, key == hintKey else { return }
            completion = (key, answer)
        }
        .animation(Motion.quick, value: suggestion?.full)
        .animation(Motion.spring, value: loading)
        .animation(Motion.spring, value: kind)
        .animation(Motion.spring, value: historyRaw)
    }

    // MARK: - Поле и чипы

    private var field: some View {
        HStack(spacing: 12) {
            SonarIcon(.search, size: 22).foregroundStyle(Theme.text)
            TextField("Поиск", text: Binding(get: { query }, set: { enter($0) }))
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
                        .frame(width: 28, height: 28)
                }
                .buttonStyle(PressableStyle(scale: 0.85))
                .transition(.scale.combined(with: .opacity))
            }
        }
        .padding(.horizontal, 20)
        .frame(height: 52)
        .background(Theme.raised.opacity(0.92), in: Capsule())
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
        enter(suggestion.full, immediately: true)
    }

    private var chips: some View {
        ScrollView(.horizontal) {
            HStack(spacing: 10) {
                ForEach(Kind.allCases) { item in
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

    // MARK: - История

    @ViewBuilder
    private var historyList: some View {
        if history.isEmpty {
            HintCard(icon: offline.isOn ? .cloudOff : .search,
                     text: offline.isOn ? t("В офлайне ищем только среди скачанного и локального.")
                         : "Ищи треки, альбомы и артистов SoundCloud и Яндекс Музыки — или вставь ссылку")
                .padding(.top, 6)
        } else {
            HStack {
                Text("Недавнее")
                    .sonarFont(.small)
                    .foregroundStyle(Theme.textSecondary)
                Spacer()
                Button("Очистить") { if ownsSearch { historyRaw = "" } }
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
                            .frame(width: 36, height: 44)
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
        let item = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !item.isEmpty, !ServiceLink.looksLikeLink(item) else { return }
        var list = history.filter { $0 != item }
        list.insert(item, at: 0)
        historyRaw = list.prefix(20).joined(separator: "\n")
    }

    private func forget(_ item: String) {
        guard ownsSearch else { return }
        historyRaw = history.filter { $0 != item }.joined(separator: "\n")
    }

    // MARK: - Выдача

    @ViewBuilder
    private var results: some View {
        switch kind {
        case .all:
            trackList(Array(tracks.prefix(5)))
            if !more.artists.isEmpty { artistsRow }
            if !more.albums.isEmpty { albumsRow(more.albums, title: "Альбомы") }
            if !more.playlists.isEmpty { playlistsRow }
            if tracks.count > 5 {
                sectionTitle("Ещё треки")
                trackList(Array(tracks.dropFirst(5)), offset: 5)
            }
            if tracks.isEmpty, more.artists.isEmpty, more.albums.isEmpty, more.playlists.isEmpty, !loading {
                nothing
            }
        case .tracks:
            trackList(tracks)
            if tracks.isEmpty, !loading { nothing }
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
        Text("Ничего не нашлось")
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

    private func trackList(_ list: [Track], offset: Int = 0) -> some View {
        ForEach(Array(list.enumerated()), id: \.element.ref) { index, track in
            TrackRow(track: track, playing: engine.current?.ref == track.ref) {
                focused = false
                guard ownsSearch else { return }
                remember(query)
                engine.play(tracks, at: index + offset, context: "Поиск", tapped: true)
            }
            .coverPrefetch(list, from: index)
        }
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
        guard ownsSearch, !offline.isOn, onlineRevision == revision else { return }
        if case let .track(track) = item {
            engine.play([track], at: 0, context: "Поиск")
            return
        }
        // большой плейлист грузится секунды: второй тап не запускает вторую загрузку, новый запрос — отменяет
        guard linkPlay == nil else { return }
        let epoch = MusicCore.shared.soundCloudSessionEpoch()
        linkPlay = Task {
            defer { if ownsSearch { linkPlay = nil } }
            guard ownsSearch, revision == offline.revision, epoch == MusicCore.shared.soundCloudSessionEpoch() else { return }
            do {
                let list: [Track] = switch item {
                case let .album(album): try await MusicCore.shared.album(album.ref).tracks
                case let .playlist(playlist): try await MusicCore.shared.playlist(playlist.ref).tracks
                case let .artist(artist): try await MusicCore.shared.artist(artist.ref).tracks
                case let .track(track): [track]
                }
                guard ownsSearch, revision == offline.revision, epoch == MusicCore.shared.soundCloudSessionEpoch() else { return }
                guard !list.isEmpty else { return router.say(t("Здесь нет треков")) }
                engine.play(list, at: 0, context: "Поиск")
            } catch {
                guard ownsSearch, revision == offline.revision, epoch == MusicCore.shared.soundCloudSessionEpoch() else { return }
                router.say(t(error.localizedDescription))
            }
        }
    }

    private func open(_ item: LinkItem) {
        guard ownsSearch, !offline.isOn, onlineRevision == offline.revision else { return }
        switch item {
        case let .track(track): engine.play([track], at: 0, context: "Поиск")
        case let .album(album): router.push(.album(ref: album.ref, title: album.title), on: .search, chrome: chrome)
        case let .artist(artist): router.push(.artist(ref: artist.ref, name: artist.name), on: .search, chrome: chrome)
        case let .playlist(playlist): router.push(.playlist(playlist), on: .search, chrome: chrome)
        }
    }

    /// Запоминаем режим в момент ввода, до следующей перерисовки и отложенной работы.
    private func enter(_ text: String, immediately: Bool = false) {
        guard ownsSearch, immediately || text != query else { return }
        onlineRevision = offline.isOn ? nil : offline.revision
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
        loading = !text.isEmpty
        guard !text.isEmpty else { return }
        let revision = offline.revision
        let local = offline.isOn || onlineRevision != revision
        let service = source
        let category = kind
        let wantsMore = category != .tracks
        let epoch = !local && (service == .soundcloud || isLink) ? MusicCore.shared.soundCloudSessionEpoch() : nil
        @MainActor func current() -> Bool {
            ownsSearch && revision == offline.revision && service == source && category == kind &&
            (epoch == nil || epoch == MusicCore.shared.soundCloudSessionEpoch())
        }
        task = Task {
            defer { if ownsSearch { loading = false } }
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
                if ServiceLink.looksLikeLink(text) {
                    let item = try await MusicCore.shared.resolveLink(text)
                    guard current() else { return }
                    link = item
                    if case let .track(track) = item { tracks = [track] } else { tracks = [] }
                } else {
                    async let found = Self.findTracks(text, in: service)
                    async let extra: SearchResults? = wantsMore ? (try? await Self.findMore(text, in: service)) : nil
                    let list = try await found
                    let rest = await extra
                    guard current() else { return }
                    var answer = rest ?? SearchResults()
                    answer.tracks = list
                    let ordered = SearchMatch(text).ordered(answer)
                    tracks = ordered.tracks
                    more = ordered
                }
            } catch {
                guard current() else { return }
                self.error = t(error.localizedDescription)
            }
        }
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
