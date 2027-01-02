import SwiftUI
import UIKit

/// Страница списка треков (`IMG_6770`): сверху ‹ · поиск · фильтр · ⋮, крупный значок (♥ у Любимых) или
/// обложка, название и число треков, «▶ Слушать / ⏸ Пауза», ⤮, ✎; ниже — треки. ✎ — режим выбора
/// (`IMG_6771`, `IMG_6772`): ✕ / ✓ сверху, тап выбирает трек, ≡ тянет его выше-ниже, снизу капсула
/// «Выбрано N треков» с действиями. Изменения применяются по ✓, ✕ — отменяет.
struct PlaylistScreen: View {
    enum Source: Hashable {
        case liked
        case downloaded
        case recent
        case service(ServicePlaylist)
        /// Свой плейлист Sonar (`PlaylistStore`).
        case sonar(String)
        /// Подборка Главной (`HomeFeed`).
        case mix(HomeMix)
    }

    let source: Source
    var originScope: RemoteLibraryScope? = nil
    @Environment(PlaybackEngine.self) private var engine
    @Environment(LibraryStore.self) private var library
    @Environment(ChromeState.self) private var chrome
    @Environment(Router.self) private var router
    @Environment(OfflineMode.self) private var offline
    @Environment(\.dismiss) private var dismiss
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    @State private var loaded: [Track] = []
    @State private var loadedRemoteScope: RemoteLibraryScope?
    @State private var remoteLoadID = UUID()
    @State private var remoteInvalidated = false
    @State private var loading = false
    @State private var failed: String?
    @State private var searching = false
    @State private var query = ""
    @State private var filter: LibraryView.SourceFilter = .all
    @Environment(PlaylistMenuPresenter.self) private var playlistMenu
    @State private var menuID: UUID?
    /// Цвета обложек последних лайков для верха «Любимых» (`systemGlow`); пусто — статичный цвет.
    @State private var likedGlow: [Color] = []
    @State private var glowScroll = GlowScroll()
    /// Ширина ряда действий (`onGeometryChange`) — по ней `actions` выбирает один ряд или два.
    @State private var actionsWidth: CGFloat = 0
    /// Лист «Пригласить друга» для своего плейлиста (id).
    @State private var inviteFor: String?
    /// «Выйти из совместного плейлиста?» — подтверждение, как на ПК (id, мой ник).
    @State private var leaveTarget: (id: String, me: String)?
    @State private var showConvert = false
    @State private var showExport = false
    @State private var setSession: BlendSetStore.Session?
    /// «Найти дубли» — лист для своего плейлиста.
    @State private var showDupes = false
    @State private var libraryBatch: LibraryBatchSheet.Request?
    @State private var editions: SongEditionsSheet.Request?
    /// «Удалить скачанное» — подтверждение с числом треков и местом.
    @State private var confirmClearDownloads = false
    @State private var renaming = false
    @State private var nameDraft = ""
    @State private var confirmDelete = false
    private struct RecoAction: Equatable {
        let origin: String
        let scope: String
        let linkedID: String?
    }
    private struct RecoDelete {
        let id: String
        let origin: String
        let scope: String
        let name: String
    }
    @State private var recoOwner: String?
    @State private var recoDelete: RecoDelete?
    /// «Скачать всё» больше 50 треков или 1 ГБ — сначала спросить (`docs/OFFLINE.md` §8.2).
    @State private var batch: DownloadPlan.Batch?
    @State private var batchOwner: ListeningSession?
    @State private var batchSource: SonarPlaylist?
    @State private var addAllToPlaylist = false
    @FocusState private var searchFocused: Bool

    // режим выбора
    private enum EditFocus: Hashable { case row(Int), done }
    @AccessibilityFocusState(for: .voiceOver) private var editFocus: EditFocus?
    @Environment(\.accessibilityVoiceOverEnabled) private var voiceOver
    @State private var pendingEditFocus: EditFocus?
    @State private var editing = false
    @State private var draft = PlaylistDraft()
    @State private var editOwner: ListeningSession?
    @State private var dragIndex: Int?
    @State private var dragConsumed: CGFloat = 0
    @State private var dragOffset: CGFloat = 0

    static let editRowHeight: CGFloat = 64

    private var downloads: DownloadStore { DownloadStore.shared }
    private var store: PlaylistStore { PlaylistStore.shared }

    private var own: SonarPlaylist? {
        if case let .sonar(id) = source { return store.playlist(id) }
        return nil
    }

    // MARK: - Данные

    private var title: String {
        switch source {
        case .liked: "Любимые"
        case .downloaded: t("Скачанное")
        case .recent: "Недавнее"
        case let .service(playlist): playlist.title
        case .sonar: own?.name ?? t("Плейлист Sonar")
        case .mix(.forYou): VisualBeta.enabled ? "Для тебя" : "Для вас"
        case .mix(.discoveries): "Открытия"
        case .mix(.capsule): t("Капсула дня")
        }
    }

    /// Имя файла экспорта: свои названия (Любимые, Скачанные, Недавнее) — на языке интерфейса.
    private var exportName: String {
        switch source {
        case .service, .sonar: title
        default: t(title)
        }
    }

    /// В офлайне — только то, что есть на телефоне (`docs/OFFLINE.md` §6: недоступное скрыто).
    private var tracks: [Track] {
        offline.isOn ? offline.filter.tracks(allTracks) : allTracks
    }

    private func setSource(_ tracks: [Track]) -> SetSource {
        let key: String
        var ids: [String]?
        switch source {
        case .liked: key = "liked"
        case .downloaded: key = "downloaded"
        case .recent: key = "recent"
        case .mix(let mix): key = "mix:" + mix.rawValue
        case .service(let list): key = "service:" + list.ref
        case .sonar(let id):
            key = "sonar:\(id):\(own?.createdAt ?? 0)"
            ids = own.map(PlaylistItemIDs.keys)
        }
        return .init(key: key, tracks: tracks, itemIds: ids)
    }

    private var allTracks: [Track] {
        switch source {
        case .liked: library.liked
        case .downloaded: downloads.downloaded
        case .recent: PlayHistory.shared.recent
        case .service: validRemoteRoute && loadedRemoteScope?.isCurrent() == true ? loaded : []
        case .sonar: own?.tracks ?? []
        case .mix(.forYou): HomeFeed.shared.forYou
        case .mix(.discoveries): HomeFeed.shared.discoveries
        case .mix(.capsule): CapsuleStore.shared.tracks
        }
    }

    // Индекс видимой строки меняется при поиске. Ранг вхождения берём до него.
    private var allowedIndices: Set<Int>? {
        own?.allowedIndices(limit: SonarDeep.myPlaylistLimit)
    }

    private var limitHint: String? {
        guard allowedIndices != nil else { return nil }
        return t("В этом плейлисте можно слушать первые {n} треков", ["n": String(PlaylistAccess.freeRows)])
    }

    private func excluded(_ count: Int) -> String {
        t("В очередь не попадут {n}", ["n": tracksCount(count)])
    }

    private func enqueueList(next: Bool) {
        let available = offline.filter
        let rows = PlaylistRows(allTracks, allowed: allowedIndices, playlist: own) { available.isAvailable($0.ref) }
        let selected = rows.visible.filter { rows.position(of: $0) != nil }
        guard !selected.isEmpty else { router.say(excluded(rows.visible.count)); return }
        engine.enqueue(next ? Array(selected.reversed()) : selected, from: own, next: next)
        router.say(next ? t("Треки будут играть следующими") : t("Треки добавлены в очередь"))
    }

    private var availableQueue: [Track] {
        guard let allowed = allowedIndices else { return tracks }
        let available = offline.filter
        return PlaylistRows(allTracks, allowed: allowed) { available.isAvailable($0.ref) }.playable
    }

    private var shown: PlaylistRows {
        let q = query.trimmingCharacters(in: .whitespaces)
        let available = offline.filter
        return PlaylistRows(allTracks, allowed: allowedIndices, playlist: own) { track in
            filter.keeps(track.ref) && available.isAvailable(track.ref)
                && (q.isEmpty || track.title.localizedCaseInsensitiveContains(q) || track.artist.localizedCaseInsensitiveContains(q))
        }
    }

    private var editable: Bool {
        // офлайн: правка списка по урезанному виду перемешала бы скрытое — только чтение (Скачанные можно)
        if offline.isOn, source != .downloaded { return false }
        return switch source {
        case .liked, .downloaded, .sonar: true
        default: false
        }
    }

    /// Где работает «Найти дубли»: свои плейлисты и Любимые.
    private var dupesSource: DupesSource? {
        switch source {
        case let .sonar(id): .playlist(id)
        case .liked: .liked
        default: nil
        }
    }

    /// Порядок можно менять у Любимых и своих плейлистов (Скачанные — по дате загрузки).
    private var reorderable: Bool {
        guard !offline.isOn else { return false }
        return switch source {
        case .liked, .sonar: true
        default: false
        }
    }

    /// «Слушать» ⇄ «Пауза»: играет эта подборка — пауза, на паузе — продолжить с места.
    private var listen: ListenAction {
        if let bound = engine.playlistContextID, bound != own?.id { return .start }
        if let own, own.owner == nil, !own.isCollab, engine.playlistContextID != own.id, SonarDeep.myQuotasOn { return .start }
        return .resolve(page: title, context: engine.contextTitle, isWave: engine.isWave, hasCurrent: engine.current != nil, isPlaying: engine.isPlaying, ended: engine.queueEnded)
    }

    // MARK: - Вид

    private var validRemoteRoute: Bool {
        if case .service = source { return !remoteInvalidated && originScope?.isCurrent() == true }
        return true
    }

    var body: some View {
        if validRemoteRoute {
            page
        } else {
            // Do not render the former account's title, cover, tracks, sheets or menus.
            Color.clear
                .pageBackground()
                .task { dismiss() }
        }
    }

    @ViewBuilder private var legacyHeader: some View {
        artwork
            .frame(maxWidth: .infinity)
            .padding(.top, VisualBeta.enabled ? Sp.s3 : (editing ? 24 : 34))
        // у обычного плейлиста название уже в шапке («‹ Название ⋯»); крупный заголовок — у Любимых, Скачанных,
        // Недавних и в режиме выбора
        if hasBigTitle {
            Text(title)
                .font(VisualBeta.enabled ? .largeTitle.bold() : .system(size: 44, weight: .bold))
                .foregroundStyle(Theme.text)
                .lineLimit(2)
                .minimumScaleFactor(0.6)
                .padding(.top, VisualBeta.enabled ? Sp.s3 : (editing ? 18 : 44))
        }
        Text(countLine)
            .font(.system(size: 17))
            .foregroundStyle(Theme.textSecondary)
            .contentTransition(.numericText())
            .padding(.top, hasBigTitle ? 2 : (VisualBeta.enabled ? Sp.s3 : 20))
    }

    private var playlistContent: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 0) {
                if VisualBeta.enabled && !editing {
                    VisualListHeading(title: title, detail: countLine) {
                        artwork
                    } tools: {
                        listTools
                    }
                } else {
                    legacyHeader
                }
                if let hint = limitHint {
                    Text(hint)
                        .sonarFont(.small).foregroundStyle(Theme.textSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                        .padding(.top, Sp.s1)
                }
                if !editing {
                    if VisualBeta.enabled {
                        if !tracks.isEmpty && (allowedIndices == nil || !shown.playable.isEmpty) {
                            VisualPlayActions(pausedOnTap: listen.showsPause, listen: toggleList) { play(shuffle: true) }
                        }
                    } else {
                        actions.padding(.top, 20)
                            .transition(.opacity.combined(with: .scale(scale: 0.97, anchor: .top)))
                    }
                }
                list
                    .padding(.top, VisualBeta.enabled ? Sp.s3 : (editing ? 18 : 22))
            }
            .padding(.horizontal, VisualBeta.enabled ? Sp.gutter : Theme.gutter)
            .padding(.bottom, BottomChrome.nestedListInset)
        }
        .modifier(LibraryList<PlaylistSpot.Anchor>())
        .scrollIndicators(.hidden)
        .scrollDismissesKeyboard(.immediately)
        .scrollDisabled(dragIndex != nil)
        .onScrollGeometryChange(for: CGFloat.self) { $0.contentOffset.y + $0.contentInsets.top } action: { _, offset in
            glowScroll.update(offset)
            if !editing { chrome.scrolled(to: offset) }
        }
        .pullRefresh(enabled: canRefresh) { await refresh() }
        .playlistToolbar {
            topBar
            if searching, !editing {
                searchField
                    .padding(.top, 12)
                    .transition(.opacity)
            }
        }
        .background { if let glow = systemGlow { ScrollingGlow(colors: glow, covers: meltCovers, scroll: glowScroll) } }
        .pageBackground()
        .overlay(alignment: .bottom) {
            if editing {
                VStack(spacing: Sp.s1) {
                    let skipped = draft.selected.count - liveSelection.queue.count
                    if skipped > 0 {
                        Text(excluded(skipped))
                            .sonarFont(.small).foregroundStyle(Theme.text)
                            .multilineTextAlignment(.center).fixedSize(horizontal: false, vertical: true)
                            .padding(.horizontal, Sp.s3).padding(.vertical, Sp.s1)
                            .background(Theme.raised, in: RoundedRectangle(cornerRadius: 12))
                    }
                    selectionPanel
                }
                    .padding(.horizontal, Theme.gutter)
                    .padding(.bottom, 6)
                    .transition(.move(edge: .bottom).combined(with: .opacity))
            }
        }
    }

    private var observedPlaylist: some View {
        ScrollViewReader { proxy in
            playlistContent
                .task(id: pendingEditFocus) {
                    guard let target = pendingEditFocus, editing, voiceOver else { return }
                    if case .row = target { proxy.scrollTo(target, anchor: .center) }
                    await Task.yield()
                    guard !Task.isCancelled, editing, pendingEditFocus == target else { return }
                    editFocus = target
                    pendingEditFocus = nil
                }
        }
        .animation(reduceMotion ? nil : Motion.spring, value: editing)
        .animation(reduceMotion ? nil : Motion.spring, value: searching)
        .animation(Motion.spring, value: tracks.count)
        .task(id: source) { recoOwner = RemoteLibraryScope.ownerKey; await load() }
        .onChange(of: RemoteLibraryScope.ownerKey) { _, _ in invalidateRemotePage() }
        .onChange(of: ListeningSession.current) { _, owner in
            if let menuID { playlistMenu.close(id: menuID) }
            if editing, editOwner != owner { finishEditing(apply: false) }
        }
        .onReceive(NotificationCenter.default.publisher(for: .servicesChanged)) { _ in invalidateRemotePage() }
        .task(id: glowCovers) { await loadLikedGlow() }
        .onChange(of: own == nil) { _, gone in
            // свой плейлист удалили (здесь или синком) — назад
            if gone, case .sonar = source { dismiss() }
        }
    }

    private var playlistWithAlerts: some View {
        observedPlaylist
        .alert(t("Переименовать"), isPresented: $renaming) {
            TextField(t("Название"), text: $nameDraft)
            Button(t("Отмена"), role: .cancel) {}
            Button(t("Сохранить")) {
                if case let .sonar(id) = source { store.rename(id, to: nameDraft) }
            }
        }
        .confirmationDialog(
            t("Удалить {tracks} с телефона? Освободится {size}.", [
                "tracks": tracksCount(DownloadStore.shared.downloaded.count),
                "size": DownloadPlan.bytesText(DownloadStore.shared.totalBytes),
            ]) + (DownloadStore.shared.progress.isEmpty ? "" : " " + t("Загрузки в очереди тоже отменятся.")),
            isPresented: $confirmClearDownloads, titleVisibility: .visible
        ) {
            Button(t("Удалить скачанное"), role: .destructive) {
                DownloadStore.shared.removeAll()
                router.say(t("Скачанное удалено"))
                dismiss()
            }
            Button(t("Отмена"), role: .cancel) {}
        }
        .alert(t("Скачать всё?"), isPresented: Binding(get: { batch != nil }, set: { if !$0 { batch = nil } }), presenting: batch) { batch in
            Button(t("Отмена"), role: .cancel) {}
            Button(t("Скачать")) {
                guard batchOwner == .current, !offline.isOn, batchSource == own else { return }
                let available = availableQueue.filter { !downloads.isDownloaded($0.ref) && !downloads.isQueued($0.ref) }
                guard available == batch.tracks else {
                    router.say(t("Плейлист изменился. Открой его заново."))
                    return
                }
                startDownloads(available)
            }
        } message: { batch in
            Text(batch.summary + "\n" + t("Не закрывай Sonar, пока качается"))
        }
        .alert(t("Удалить плейлист?"), isPresented: $confirmDelete) {
            Button(t("Отмена"), role: .cancel) {}
            Button(t("Удалить"), role: .destructive) {
                guard case let .sonar(id) = source else { return }
                let name = title
                store.delete(id)
                router.say(t("Плейлист «{name}» удалён", ["name": name]))
            }
        } message: {
            Text(t("Треки останутся в Любимых и сервисах — удалится только список"))
        }
        .alert(t("Удалить плейлист?"),
               isPresented: Binding(get: { recoDelete != nil }, set: { if !$0 { recoDelete = nil } }),
               presenting: recoDelete) { target in
            Button(t("Отмена"), role: .cancel) {}
            Button(t("Удалить"), role: .destructive) {
                guard target.scope == RemoteLibraryScope.ownerKey, target.origin == recoSource,
                      store.removeRecommendation(id: target.id, source: target.origin, me: AccountStore.shared.user?.username) else { return }
                router.say(t("Плейлист «{name}» удалён", ["name": target.name]))
            }
        } message: { _ in
            Text(t("Треки останутся в Любимых и сервисах — удалится только список"))
        }
        .onDisappear {
            if let menuID { playlistMenu.close(id: menuID) }
            if editing { finishEditing(apply: false) }
        }
        .alert(t("Выйти из совместного плейлиста?"), isPresented: Binding(get: { leaveTarget != nil }, set: { if !$0 { leaveTarget = nil } })) {
            Button(t("Выйти"), role: .destructive) {
                guard let target = leaveTarget else { return }
                Task {
                    do {
                        try await CollabClient.leave(target.id, username: target.me)
                        router.say(t("Готово: тебя больше нет в этом плейлисте"))
                    } catch {
                        router.say(error.localizedDescription)
                    }
                }
            }
            Button(t("Отмена"), role: .cancel) {}
        } message: {
            Text(t("Он пропадёт из твоей медиатеки, а твои треки в нём останутся у остальных."))
        }
    }

    private var page: some View {
        playlistWithAlerts
        .sheet(item: Binding(get: { inviteFor.map(InviteTarget.init) }, set: { inviteFor = $0?.id })) { target in
            InviteFriendSheet(playlistID: target.id, already: Set(own?.collaborators ?? [])) { message in
                inviteFor = nil
                router.say(message)
            }
            .presentationDetents([.medium, .large])
            .presentationDragIndicator(.visible)
            .presentationCornerRadius(30)
            .presentationBackground(Theme.background)
        }
        .sheet(isPresented: $addAllToPlaylist) {
            let scope = loadedRemoteScope
            AddToPlaylistSheet(tracks: tracks, stillCurrent: {
                if case .service = source { return scope?.isCurrent() == true }
                return true
            }) { message in
                addAllToPlaylist = false
                router.say(message)
            }
            .presentationDetents([.medium, .large])
            .presentationDragIndicator(.visible)
            .presentationCornerRadius(30)
            .presentationBackground(Theme.background)
        }
        .sheet(isPresented: $showConvert) {
            ConvertSheet(title: title, tracks: tracks)
                .presentationDetents([.large])
                .presentationCornerRadius(30)
                .presentationBackground(Theme.background)
        }
        .sheet(item: $libraryBatch) { request in
            LibraryBatchSheet(request: request)
                .presentationDetents([.large])
                .presentationDragIndicator(.visible)
                .presentationCornerRadius(30)
                .presentationBackground(Theme.background)
        }
        .sheet(item: $editions) { request in
            SongEditionsSheet(request: request)
                .presentationDetents([.large])
                .presentationDragIndicator(.visible)
                .presentationCornerRadius(30)
                .presentationBackground(Theme.background)
        }
        .sheet(isPresented: $showDupes) {
            if let dupes = dupesSource {
                DupesSheet(source: dupes, title: title)
                    .presentationDetents([.large])
                    .presentationDragIndicator(.visible)
                    .presentationCornerRadius(30)
                    .presentationBackground(Theme.background)
            }
        }
        .sheet(item: $setSession) { session in
            SetBuilderSheet(session: session) {
                let list = allTracks
                guard setSource(list) == session.source else { return [] }
                return Array(list.prefix(SetBuilder.maxTracks))
            }
                .presentationDetents([.large])
                .presentationDragIndicator(.visible)
                .presentationCornerRadius(30)
                .presentationBackground(Theme.background)
        }
        .sheet(isPresented: $showExport) {
            ExportSheet(name: exportName, tracks: tracks)
                .presentationDetents([.medium, .large])
                .presentationDragIndicator(.visible)
                .presentationCornerRadius(30)
                .presentationBackground(Theme.background)
        }
    }

    private var topBar: some View {
        HStack(spacing: isSystemList || editing ? 12 : 6) {
            if editing {
                CircleButton(icon: .close, label: "Отменить") { finishEditing(apply: false) }
                    .transition(.scale.combined(with: .opacity))
                Spacer()
                CircleButton(icon: .check, label: "Готово") { finishEditing(apply: true) }
                    .accessibilityFocused($editFocus, equals: .done)
                    .transition(.scale.combined(with: .opacity))
            } else {
                CircleButton(icon: .back, label: "Назад") { dismiss() }
                if VisualBeta.enabled || isSystemList {
                    Spacer()
                } else {
                    HeaderTitleCapsule(title: title)
                }
                searchButton
                filterMenu
                CircleButton(icon: .more, label: "Меню списка", action: openMenu)
            }
        }
    }

    private func openMenu() {
        let id = UUID()
        menuID = id
        let owner = ListeningSession.current
        playlistMenu.present(id: id) {
            PlaylistSheet(
                title: title, count: tracks.count, canEdit: editable,
                canDownload: source != .downloaded && !offline.isOn,
                play: { if owner == .current { play(shuffle: false) } },
                shuffle: { if owner == .current { play(shuffle: true) } },
                download: { if owner == .current { downloadAll() } },
                edit: { if owner == .current { startEditing() } },
                convert: { if owner == .current { showConvert = true } },
                rows: owner == .current ? menuRows : [], hint: limitHint, menuID: id
            )
        }
    }

    /// Любимые, Скачанные, Недавние: крупная иконка, крупный заголовок, кнопки сверху (как просил владелец, 2026-12-13).
    /// Остальные списки — шапка «‹ Название ⋯» как на экранах настроек.
    private var isSystemList: Bool {
        switch source {
        case .liked, .downloaded, .recent: true
        case .service, .sonar, .mix: false
        }
    }

    private var hasBigTitle: Bool { isSystemList || editing }

    /// Цвет сверху у системных списков. Любимые — смесь цветов обложек трёх последних лайков (серые обложки
    /// пропускаются), нет цветных — один розово-красный. Скачанные — зелёный, Недавние — синий.
    private var systemGlow: [Color]? {
        switch source {
        case .liked: likedGlow.isEmpty ? [Theme.accent] : likedGlow
        case .downloaded: [Color(red: 0.16, green: 0.66, blue: 0.48)]
        case .recent: [Color(red: 0.28, green: 0.46, blue: 0.92)]
        case .service, .sonar, .mix: nil
        }
    }

    /// Обложки трёх последних лайков (верх списка Любимых): по смене пересчитывается `likedGlow`.
    private var glowCovers: [String] {
        guard case .liked = source else { return [] }
        return library.liked.prefix(3).compactMap(\.coverURL)
    }

    /// Обложки для «Расплава» сверху Любимых: пока цвета не посчитаны — страница без картинок, потом они плавно появляются.
    private var meltCovers: [String] { likedGlow.isEmpty ? [] : glowCovers }

    private func loadLikedGlow() async {
        guard case .liked = source else { return }
        var colors: [Color] = []
        for raw in glowCovers {
            guard let url = URL(string: raw),
                  let image = await ImageLoader.shared.image(url, px: 48)?.cgImage,
                  let accent = ThemeStore.sample(cgImage: image)?.accent else { continue }
            colors.append(Color(accent))
        }
        withAnimation(.easeInOut(duration: 0.6)) { likedGlow = colors }
    }

    private var searchButton: some View {
        CircleButton(icon: searching ? .close : .search, label: "Поиск в списке") {
            searching.toggle()
            if !searching { query = "" }
        }
    }

    private var filterMenu: some View {
        Menu {
            Picker("Сервис", selection: $filter) {
                ForEach(LibraryView.SourceFilter.allCases, id: \.self) { Text($0.rawValue).tag($0) }
            }
            LibraryDensityPicker()
        } label: {
            SonarIcon(.filter, filled: filter != .all, size: 22)
                .foregroundStyle(filter == .all ? Theme.text : Theme.accent)
                .frame(width: 52, height: 52)
                .background { GlassFill(shape: Circle(), overScrollingContent: true) }
                .contentShape(Circle())
        }
        .accessibilityLabel("Фильтр")
    }

    private var searchField: some View {
        HStack(spacing: 10) {
            SonarIcon(.search, size: 20).foregroundStyle(Theme.textSecondary)
            TextField("Найти в «\(title)»", text: Binding(get: { query }, set: { value in
                // Открытая клавиатура не должна менять список за меню.
                if playlistMenu.entry == nil { query = value }
            }))
                .focused($searchFocused)
                .onAppear { searchFocused = true }
                .autocorrectionDisabled()
                .textInputAutocapitalization(.never)
                .foregroundStyle(Theme.text)
        }
        .padding(.horizontal, 18)
        .frame(height: 48)
        .background { GlassFill(shape: Capsule(), overScrollingContent: true) }
    }

    @ViewBuilder
    private var artwork: some View {
        switch source {
        case .liked: bigIcon(.heart)
        case .downloaded: bigIcon(.download)
        case .recent: bigIcon(.history)
        case .mix:
            PlaylistCollage(covers: Covers.collage(tracks), cornerRadius: VisualBeta.enabled ? 14 : 24)
                .frame(width: VisualBeta.enabled ? VisualBeta.listArt : 220, height: VisualBeta.enabled ? VisualBeta.listArt : 220)
                .shadow(color: Theme.glow.opacity(0.35), radius: 24, y: 10)
        case let .service(playlist):
            CoverImage(url: playlist.coverURL, cornerRadius: VisualBeta.enabled ? 14 : 24)
                .frame(width: VisualBeta.enabled ? VisualBeta.listArt : 220, height: VisualBeta.enabled ? VisualBeta.listArt : 220)
                .shadow(color: Theme.glow.opacity(0.35), radius: 24, y: 10)
        case .sonar:
            PlaylistCollage(covers: own?.covers ?? [], cornerRadius: VisualBeta.enabled ? 14 : 24)
                .frame(width: editing ? 0 : (VisualBeta.enabled ? VisualBeta.listArt : 220), height: editing ? 0 : (VisualBeta.enabled ? VisualBeta.listArt : 220))
                .opacity(editing ? 0 : 1)
                .shadow(color: Theme.glow.opacity(0.35), radius: 24, y: 10)
        }
    }

    private func bigIcon(_ icon: IconName) -> some View {
        SonarIcon(icon, filled: true, size: editing ? 0 : (VisualBeta.enabled ? 58 : 92))
            .foregroundStyle(Theme.text.opacity(0.92))
            .frame(height: editing ? 0 : (VisualBeta.enabled ? 66 : 100))
            .opacity(editing ? 0 : 1)
    }

    /// Один ряд, если капсуле «Слушать» остаётся не меньше `ListenCapsuleMetrics.minimumWidth`; иначе капсула во всю
    /// ширину, а все круглые кнопки — вторым рядом по центру. Иерархия одна (`AnyLayout` меняет только раскладку),
    /// поэтому `@State` кнопок (крутилка «Поделиться», открытый лист) переживает смену раскладки.
    private var actions: some View {
        let oneRow = ListenCapsuleMetrics.fitsInOneRow(available: actionsWidth, circleCount: circleCount)
        let layout = oneRow
            ? AnyLayout(HStackLayout(spacing: ListenCapsuleMetrics.rowSpacing))
            : AnyLayout(VStackLayout(spacing: ListenCapsuleMetrics.rowSpacing))
        return layout {
            listenButton
            HStack(spacing: ListenCapsuleMetrics.rowSpacing) { secondaryActions }
        }
        .frame(maxWidth: .infinity)
        .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { actionsWidth = $0 }
    }

    // Удаление последней песни не должно заодно спрятать отзыв действующей ссылки.
    private var canShareList: Bool {
        !tracks.isEmpty || (ListShare.liveSource(ownPlaylistID) != nil && !offline.isOn && AccountStore.shared.signedIn)
    }

    /// Сколько круглых кнопок в `secondaryActions` (условия — те же, что там).
    private var circleCount: Int {
        1 + (editable ? 1 : 0) + (canSaveMine ? 1 : 0) + (canShareList ? 1 : 0)
    }

    private func toggleList() {
        switch listen {
        case .pause: engine.userPause()
        case .resume: engine.userResume()
        case .start: play(shuffle: false)
        }
    }

    private var listenButton: some View {
        ListenCapsuleButton(playing: listen.showsPause, minWidth: ListenCapsuleMetrics.minimumWidth) { toggleList() }
        .disabled(tracks.isEmpty || (allowedIndices != nil && shown.playable.isEmpty))
    }

    @ViewBuilder
    private var secondaryActions: some View {
        CircleButton(icon: .shuffle, label: t("Перемешать")) { play(shuffle: true) }
            .disabled(tracks.isEmpty || (allowedIndices != nil && shown.playable.isEmpty))
        listTools
    }

    private var toolSize: CGFloat { VisualBeta.enabled ? 44 : ListenCapsuleMetrics.circleSide }

    @ViewBuilder private var listTools: some View {
        if editable && (!VisualBeta.enabled || !tracks.isEmpty) {
            CircleButton(icon: .edit, size: toolSize, label: "Редактировать", action: startEditing)
                .disabled(tracks.isEmpty)
        }
        // «В медиатеку» и «Поделиться» — рядом со «Слушать» (просьба владельца 2026-11-30)
        if canSaveMine && (!VisualBeta.enabled || !tracks.isEmpty) {
            // ⊕ — одна кнопка «в свои» везде (COMMUNITY Э10); у своего плейлиста — новая копия
            let shownAction = recoAction
            CircleButton(icon: mineIcon, size: toolSize, label: mineLabel) {
                saveMine(expectedReco: shownAction)
                Haptics.select()
            }
            .disabled(tracks.isEmpty || (isRecommendation && recoSource == nil))
            .transition(.scale.combined(with: .opacity))
        }
        if canShareList {
            ListShareButton(kind: "playlist", name: exportName, tracks: tracks, fallback: shareText,
                            playlistID: ownPlaylistID, size: toolSize)
        }
    }

    /// ⊕ есть у плейлиста сервиса (не в офлайне), подборки, «Недавнего» и своего плейлиста.
    private var canSaveMine: Bool {
        switch source {
        case .service: !offline.isOn
        case .mix, .recent, .sonar: true
        default: false
        }
    }

    /// id своего плейлиста Sonar — для живой ссылки «Поделиться» (`ListShareLive`); у остальных — nil.
    private var ownPlaylistID: String? {
        if case let .sonar(id) = source { return id }
        return nil
    }

    private var isOwnList: Bool {
        if case .sonar = source { return true }
        return false
    }

    private var isRecommendation: Bool {
        if case .mix = source { return true }
        return false
    }

    private var recoSource: String? {
        guard case let .mix(mix) = source, recoOwner == RemoteLibraryScope.ownerKey else { return nil }
        let shelf: String = switch mix {
        case .forYou: "for-you"
        case .discoveries: "discoveries"
        case .capsule: "capsule"
        }
        return PlaylistCopy.recommendationSource(shelf: shelf, refs: allTracks.map(\.ref))
    }

    private var savedReco: SonarPlaylist? {
        recoSource.flatMap { store.recommendationPlaylist(source: $0, me: AccountStore.shared.user?.username) }
    }

    private var recoAction: RecoAction? {
        guard let origin = recoSource else { return nil }
        return RecoAction(origin: origin, scope: RemoteLibraryScope.ownerKey, linkedID: savedReco?.id)
    }

    private var mineIcon: IconName { savedReco == nil ? .addCircle : .minusCircle }
    private var mineLabel: String {
        if savedReco != nil { return t("Убрать из моих плейлистов") }
        return isOwnList ? t("Сделать копию") : t("В мои плейлисты")
    }

    /// «В мои плейлисты» (COMMUNITY Э10): копия без подтверждения, тост с «Открыть». Сервис — с памятью источника
    /// (второй раз — «Уже в твоих плейлистах» с «Ещё копия»); подборка — переключатель связанного снимка,
    /// «Недавнее» и свой — намеренная новая копия.
    /// Копируется весь список (`allTracks`), не только то, что видно в офлайне, — как на ПК и в Медиатеке.
    private func saveMine(expectedReco: RecoAction? = nil) {
        // быстрый двойной тап — одна копия (вызов синхронный, второй тап приходит в тот же миг)
        guard Date().timeIntervalSince(lastSave) > 1 else { return }
        lastSave = Date()
        let open: (String) -> Void = { id in router.push(.sonarPlaylist(id: id), on: chrome.tab, chrome: chrome) }
        switch source {
        case let .service(playlist):
            guard let scope = loadedRemoteScope, scope.isCurrent() else { return }
            SaveToMine.save(name: playlist.title, tracks: allTracks, source: playlist.ref, router: router,
                            stillCurrent: { scope.isCurrent() }, open: open)
        case .mix:
            // The menu may still display an old snapshot or the old add/remove action.
            guard let expectedReco, expectedReco == recoAction, recoDelete == nil else { return }
            let origin = expectedReco.origin
            if let existing = savedReco {
                recoDelete = RecoDelete(id: existing.id, origin: origin, scope: RemoteLibraryScope.ownerKey, name: existing.name)
                return
            }
            let name = PlaylistCopy.copyName(t(title), taken: store.playlists.map(\.name), word: t("копия"))
            guard let id = store.saveRecommendation(name: name, tracks: allTracks, source: origin,
                                                    me: AccountStore.shared.user?.username) else {
                router.say(t("Не удалось сохранить плейлист"))
                return
            }
            let scope = RemoteLibraryScope.ownerKey
            router.say(t("Сохранено в мои плейлисты"), seconds: SaveToMine.toastSeconds, actions: [
                Router.ToastAction(label: t("Открыть")) {
                    guard scope == RemoteLibraryScope.ownerKey else { return }
                    open(id)
                },
            ])
        case .recent:
            SaveToMine.save(name: t(title), tracks: allTracks, router: router, open: open)
        case .sonar:
            // своё название не переводим: плейлист «Очередь» не должен стать «Queue (copy)»
            SaveToMine.save(name: title, tracks: allTracks, router: router, open: open)
        default:
            break
        }
    }

    @State private var lastSave = Date.distantPast

    /// «Поделиться» без входа или в офлайне: название и треки строками «Исполнитель — Название» (до 50); со входом —
    /// ссылка `/p/<код>` (`ListShareButton`, `docs/PACK_2.md` §7).
    private var shareText: String {
        let list = tracks.prefix(50).enumerated().map { "\($0.offset + 1). \($0.element.artist) — \($0.element.title)" }
        let more = tracks.count > 50 ? ["… " + t("и ещё {count}", ["count": "\(tracks.count - 50)"])] : []
        return ([exportName, ""] + list + more).joined(separator: "\n")
    }

    // MARK: - Список

    @ViewBuilder
    private var list: some View {
        if editing {
            editList
        } else if loading, tracks.isEmpty {
            ProgressView().tint(Theme.textSecondary).frame(maxWidth: .infinity).padding(.top, 30)
        } else if let failed, tracks.isEmpty {
            HintCard(icon: .info, text: failed)
        } else if tracks.isEmpty {
            HintCard(icon: emptyIcon, text: emptyText)
        } else {
            let rows = shown
            let list = rows.visible.map(\.track)
            let owner = ListeningSession.current
            let playlist = own
            LazyVStack(spacing: 4) {
                ForEach(Array(rows.visible.enumerated()), id: \.element.anchor) { index, spot in
                    let track = spot.track
                    let locked = rows.position(of: spot) == nil
                    TrackRow(track: track, playing: !locked && engine.current?.ref == track.ref,
                             remove: removal(for: spot, in: rows, owner: owner), swipes: !locked,
                             note: note(for: track), locked: locked,
                             occurrence: PlaylistOccurrence(playlist, spot, session: owner)) {
                        guard owner == .current else { return }
                        let current = shown
                        guard let position = current.position(of: spot) else {
                            router.say(t("За лимитом этого плейлиста"))
                            return
                        }
                        engine.play(current.playable, at: position, context: title, tapped: true, mix: isMixSource,
                                    playlist: current.provenance(limited: SonarDeep.myQuotasOn))
                    }
                    .coverPrefetch(list, from: index)
                    .modifier(LibraryRowAnchor(id: spot.anchor))
                }
            }
            .scrollTargetLayout()
            if list.isEmpty {
                Text("Ничего не нашлось")
                    .font(.system(size: 15))
                    .foregroundStyle(Theme.textSecondary)
                    .frame(maxWidth: .infinity)
                    .padding(.top, 20)
            }
        }
    }

    private var emptyIcon: IconName {
        switch source {
        case .liked: .heart
        case .downloaded: .download
        default: .music
        }
    }

    private var emptyText: String {
        switch source {
        case .liked: t("Добавь трек в Любимые, и он появится здесь")
        case .downloaded: "Скачанные треки играют без интернета. Скачать — в меню трека или плейлиста"
        case .recent: "Здесь будут треки, которые ты слушал"
        case .service: offline.isOn ? t("Плейлисты сервисов открываются только с сетью.") : "В плейлисте пусто"
        case .sonar: t("Добавляй треки через меню трека: «Добавить в плейлист».")
        case .mix: t("Слушай и лайкай дальше — здесь соберутся треки под твой вкус.")
        }
    }

    /// В своём списке команда относится только к выбранной строке.
    private func removal(for spot: PlaylistSpot, in rows: PlaylistRows, owner: ListeningSession) -> (@MainActor () -> Void)? {
        let track = spot.track
        switch source {
        case .liked:
            return { withAnimation(Motion.spring) { library.removeLiked([track.ref]) } }
        case .downloaded:
            return { withAnimation(Motion.spring) { downloads.remove(track.ref) } }
        case let .sonar(id):
            return {
                guard owner == .current else { return }
                let undo = withAnimation(Motion.spring) {
                    rows.remove(spot, from: id, in: store, stillCurrent: { owner == .current })
                }
                guard let undo else {
                    router.say(t("Нечего убирать — список уже поменялся"))
                    return
                }
                showUndo(1, owner: owner, undo: undo)
            }
        default:
            return nil
        }
    }

    private func showUndo(_ count: Int, owner: ListeningSession, undo: @escaping @MainActor () -> Int) {
        router.say(t("Убрано {tracks}", ["tracks": tracksCount(count)]), seconds: 8, actions: [
            Router.ToastAction(label: t("Отменить")) { [router] in
                guard owner == .current else { return }
                let back = withAnimation(Motion.spring) { undo() }
                router.say(back > 0 ? t("Вернул {tracks}", ["tracks": tracksCount(back)]) : t("Нечего возвращать"))
            },
        ])
    }

    // MARK: - Режим выбора

    private var liveSelection: (queue: [PlaylistSpot], locked: Set<Int>) {
        let filter = offline.filter
        return draft.selection(in: own, limit: SonarDeep.myPlaylistLimit) { filter.isAvailable($0) }
    }

    private var editList: some View {
        let locks = liveSelection.locked
        return VStack(spacing: 0) {
            ForEach(Array(draft.rows.enumerated()), id: \.element.index) { position, spot in
                let track = spot.track
                let locked = locks.contains(spot.index)
                let isSelected = draft.selected.contains(spot.index)
                let isDragged = dragIndex == spot.index
                HStack(spacing: 14) {
                    CoverImage(url: track.coverURL, cornerRadius: 10)
                        .frame(width: 50, height: 50)
                        .opacity(locked ? 0.3 : 1)
                    VStack(alignment: .leading, spacing: Sp.s1) {
                        TrackTitle(track: track, playing: !locked && engine.current?.ref == track.ref)
                            .opacity(locked ? 0.7 : 1)
                        if locked {
                            HStack(spacing: Sp.s1) {
                                SonarIcon(.lock, size: TrackLine.statusIcon)
                                Text(t("За лимитом этого плейлиста")).sonarFont(.meta)
                                    .fixedSize(horizontal: false, vertical: true)
                            }.foregroundStyle(Theme.textSecondary)
                        }
                    }
                    Spacer(minLength: 8)
                    ZStack {
                        if isSelected {
                            SonarIcon(.check, size: 26)
                                .foregroundStyle(Theme.text)
                                .transition(.scale(scale: 0.5).combined(with: .opacity))
                        } else if reorderable {
                            SonarIcon(.drag, size: 26)
                                .foregroundStyle(Theme.textSecondary)
                                .transition(.opacity)
                                .frame(width: 52, height: Self.editRowHeight)
                                .contentShape(Rectangle())
                                .highPriorityGesture(dragGesture(spot.index))
                        }
                    }
                    .frame(width: 52, height: Self.editRowHeight)
                }
                .frame(minHeight: Self.editRowHeight)
                .contentShape(Rectangle())
                .onTapGesture {
                    draft.toggle(spot.index)
                    Haptics.select()
                }
                .id(EditFocus.row(spot.index))
                .accessibilityElement(children: .ignore)
                .accessibilityLabel([track.title, track.artist, locked ? t("За лимитом этого плейлиста") : ""]
                    .filter { !$0.isEmpty }.joined(separator: ", "))
                .accessibilityValue(t("{n} из {total}", ["n": String(position + 1), "total": String(draft.rows.count)]))
                .accessibilityAddTraits(isSelected ? [.isButton, .isSelected] : .isButton)
                .accessibilityAction {
                    guard editing, editOwner == ListeningSession.current else { return }
                    draft.toggle(spot.index)
                    Haptics.select()
                }
                .accessibilityFocused($editFocus, equals: .row(spot.index))
                .accessibilityActions {
                    if reorderable, position > 0 {
                        Button(t("Выше")) { moveInEditor(spot.index, by: -1) }
                    }
                    if reorderable, position + 1 < draft.rows.count {
                        Button(t("Ниже")) { moveInEditor(spot.index, by: 1) }
                    }
                    Button(t("Удалить"), role: .destructive) { removeInEditor([spot.index]) }
                }
                .background(
                    RoundedRectangle(cornerRadius: 14, style: .continuous)
                        .fill(Theme.raised)
                        .padding(.horizontal, -8)
                        .opacity(isDragged ? 1 : 0)
                )
                .scaleEffect(isDragged ? 1.03 : 1)
                .shadow(color: .black.opacity(isDragged ? 0.35 : 0), radius: 14, y: 6)
                .offset(y: isDragged ? dragOffset : 0)
                .zIndex(isDragged ? 1 : 0)
                .animation(isDragged ? nil : Motion.spring, value: dragOffset)
                .transition(.asymmetric(insertion: .opacity, removal: .move(edge: .leading).combined(with: .opacity)))
            }
        }
        .animation(Motion.spring, value: draft.rows.map(\.index))
        .animation(Motion.quick, value: draft.selected)
    }

    private func moveInEditor(_ index: Int, by step: Int) {
        guard editing, editOwner == ListeningSession.current, editable, reorderable, dragIndex == nil,
              draft.move(index, by: step) != 0 else { return }
        Haptics.select()
        if voiceOver { pendingEditFocus = .row(index) }
    }

    private func removeInEditor(_ indices: Set<Int>) {
        guard editing, editOwner == ListeningSession.current, editable, dragIndex == nil, !indices.isEmpty else { return }
        if voiceOver {
            let focused: Int? = if case let .row(index) = editFocus { index } else { nil }
            let next = VoiceOverEditing.afterRemoval(draft.rows.map(\.index), removing: indices, focused: focused)
            pendingEditFocus = next.map(EditFocus.row) ?? .done
        }
        draft.remove(indices)
    }

    /// Тянем за ≡: строка едет за пальцем, соседи расступаются, когда она проходит половину строки.
    private func dragGesture(_ index: Int) -> some Gesture {
        DragGesture(minimumDistance: 0, coordinateSpace: .global)
            .onChanged { value in
                if dragIndex == nil {
                    dragIndex = index
                    dragConsumed = 0
                    Haptics.tap()
                }
                guard dragIndex == index else { return }
                let offset = value.translation.height - dragConsumed
                let rows = Int((offset / Self.editRowHeight).rounded())
                if rows != 0 {
                    let moved = withAnimation(Motion.spring) { draft.move(index, by: rows) }
                    dragConsumed += CGFloat(moved) * Self.editRowHeight
                    if moved != 0 { Haptics.select() }
                }
                dragOffset = value.translation.height - dragConsumed
            }
            .onEnded { _ in
                withAnimation(Motion.spring) {
                    dragIndex = nil
                    dragOffset = 0
                }
                dragConsumed = 0
            }
    }

    private var selectionPanel: some View {
        let selected = draft.selected
        let none = selected.isEmpty
        let chosen = draft.chosen
        let canEnqueue = !liveSelection.queue.isEmpty
        let allLiked = !chosen.isEmpty && (source == .liked || chosen.allSatisfy { library.isLiked($0) })
        return HStack(spacing: 4) {
            Button {
                openBatch()
            } label: {
                VStack(alignment: .leading, spacing: 2) {
                    if !none, dupesSource != nil {
                        Text(t("Изменить")).font(.subheadline).foregroundStyle(Theme.accent)
                    }
                    Text(none ? "Нажмите на треки, чтобы выбрать" : "Выбрано " + tracksCount(selected.count))
                }
                .frame(minHeight: 44)
                .contentShape(Rectangle())
            }
                .buttonStyle(.plain)
                .disabled(none || dupesSource == nil)
                .accessibilityHint(t("Изменить выбранные треки"))
                .font(.system(size: 17, weight: .semibold))
                .foregroundStyle(Theme.text)
                .lineLimit(1)
                .truncationMode(.tail)
                .contentTransition(.numericText())
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.leading, 20)
            panelButton(.listCheck, label: selected.count == draft.rows.count ? "Снять выбор" : "Выбрать все", enabled: !draft.rows.isEmpty) {
                draft.toggleAll()
            }
            panelButton(.queue, label: "В очередь", enabled: canEnqueue) {
                let queued = liveSelection.queue
                guard !queued.isEmpty else { router.say(excluded(draft.selected.count)); return }
                engine.enqueue(queued, from: own, next: false)
                router.say("В очереди: " + tracksCount(queued.count))
            }
            panelButton(.heart, filled: allLiked, label: allLiked ? "Убрать из Любимых" : "В Любимые", enabled: !none) {
                if source == .liked {
                    // Like the trash button, defer removal from this list until Done; × cancels it.
                    removeInEditor(draft.selected)
                } else {
                    if allLiked {
                        SyncService.shared.allowMassDelete(removing: chosen.count)
                        library.removeLiked(Set(chosen.map(\.ref)))
                    } else {
                        _ = library.addLikes(Array(chosen))
                    }
                }
            }
            panelButton(.trash, label: "Удалить", tint: Theme.danger, enabled: !none) {
                removeInEditor(draft.selected)
            }
            .padding(.trailing, 8)
        }
        .frame(height: 64)
        .background(.ultraThinMaterial, in: Capsule())
        .overlay(Capsule().fill(Theme.raised.opacity(0.55)).allowsHitTesting(false))
        .overlay(Capsule().strokeBorder(Theme.line))
        .shadow(color: .black.opacity(0.3), radius: 16, y: 6)
        .animation(Motion.spring, value: none)
    }

    private func panelButton(_ icon: IconName, filled: Bool = false, label: String, tint: Color? = nil,
                             enabled: Bool, action: @escaping @MainActor () -> Void) -> some View {
        Button {
            if editOwner == ListeningSession.current { action() }
        } label: {
            SonarIcon(icon, filled: filled, size: 25)
                .foregroundStyle(tint ?? Theme.text)
                .frame(width: 46, height: 56)
                .contentShape(Rectangle())
        }
        .buttonStyle(PressableStyle(scale: 0.85))
        .disabled(!enabled)
        .opacity(enabled ? 1 : 0.35)
        .accessibilityLabel(label)
    }

    /// Восстановление ссылок — второстепенный инструмент списка, а не действие в шапке.
    private var repairRow: PlaylistSheet.Row? {
        guard let source = dupesSource else { return nil }
        let marks = RemovedTracks.shared.refs
        guard !marks.isEmpty else { return nil }
        let limit = SonarDeep.myPlaylistLimit
        let result = RemovedTracks.Broken(tracks: allTracks, removed: marks, indices: allowedIndices)
        guard result.count > 0 else { return nil }
        let key = source.scanKey
        let enabled = !offline.isOn && !result.allowed.isEmpty
        let note = result.allowed.isEmpty ? t("За лимитом этого плейлиста")
            : offline.isOn ? t("Недоступно в офлайне") : t("Подобрать другой источник")
        return .init(icon: .link, title: t("Недоступные ссылки: {n}", ["n": String(result.count)]),
                     subtitle: note, enabled: enabled) {
            guard enabled, !offline.isOn, key == source.scanKey, SonarDeep.myPlaylistLimit == limit,
                  result.allowed.allSatisfy({ RemovedTracks.shared.refs.contains($0.ref) }) else { return }
            libraryBatch = .init(owner: key.session, tracks: result.allowed, excluded: result.excluded, repair: true) {
                source.scanKey == key && SonarDeep.myPlaylistLimit == limit &&
                    result.allowed.allSatisfy { RemovedTracks.shared.refs.contains($0.ref) }
            }
        }
    }

    private func openBatch() {
        guard editOwner == ListeningSession.current, let source = dupesSource else { return }
        let key = source.scanKey
        let limit = SonarDeep.myPlaylistLimit
        let selection = draft.selection(in: own, limit: limit) { _ in true }
        let locked = selection.locked.intersection(draft.selected).count
        guard selection.queue.count + locked == draft.selected.count,
              own != nil || Set(draft.chosen).isSubset(of: Set(key.tracks ?? [])) else {
            router.say(t("Данные изменились. Проверь список ещё раз."))
            return
        }
        guard !selection.queue.isEmpty else { router.say(t("За лимитом этого плейлиста")); return }
        libraryBatch = .init(owner: key.session, tracks: selection.queue.map(\.track), excluded: locked) {
            source.scanKey == key && SonarDeep.myPlaylistLimit == limit
        }
    }

    private func startEditing() {
        guard editable else { return }
        searching = false
        query = ""
        editOwner = .current
        draft = own.map { PlaylistDraft($0) } ?? PlaylistDraft(tracks)
        editing = true
        chrome.barHidden = true
    }

    /// ✓ — удалить убранные и сохранить порядок; ✕ — всё как было.
    private func finishEditing(apply: Bool) {
        let live = tracks
        let plan: PlaylistEditPlan?
        if case .sonar = source { plan = own.flatMap { draft.merge(current: $0) } }
        else { plan = draft.merge(current: live) }
        if apply, editable, editOwner == ListeningSession.current, let plan {
            switch source {
            case .liked:
                if !plan.removedRefs.isEmpty { SyncService.shared.allowMassDelete(removing: plan.removedRefs.count) }
                library.applyEditedLikes(plan.indexes.map { live[$0] }, removedRefs: plan.removedRefs)
            case .downloaded:
                for ref in plan.removedRefs { downloads.remove(ref) }
            case let .sonar(id):
                if let undo = store.applyEditedTracks(plan, in: id) {
                    showUndo(plan.removedCount, owner: .current, undo: undo)
                }
            default:
                break
            }
            if own == nil, plan.removedCount > 0 { router.say("Удалено: " + tracksCount(plan.removedCount)) }
        }
        editOwner = nil
        editing = false
        pendingEditFocus = nil
        draft = PlaylistDraft()
        dragIndex = nil
        dragOffset = 0
        dragConsumed = 0
        chrome.barHidden = false
    }

    // MARK: - Действия

    private func play(shuffle: Bool) {
        let rows = shown
        let list = rows.playable
        guard !list.isEmpty else {
            if let hint = limitHint { router.say(hint) }
            return
        }
        if shuffle != engine.shuffle { engine.toggleShuffle() }
        engine.play(list, at: shuffle ? Int.random(in: 0 ..< list.count) : 0, context: title, mix: isMixSource,
                    playlist: rows.provenance(limited: SonarDeep.myQuotasOn))
    }

    private var isMixSource: Bool {
        if case .mix = source { return true }
        return false
    }

    /// Подпись «почему здесь» — у «Открытий» и «Капсулы дня».
    private func note(for track: Track) -> String {
        switch source {
        case .mix(.discoveries): HomeFeed.shared.reason(for: track.ref)
        case .mix(.capsule): CapsuleStore.shared.note(for: track.ref)
        default: ""
        }
    }

    private func downloadAll() {
        let missing = availableQueue.filter { !downloads.isDownloaded($0.ref) && !downloads.isQueued($0.ref) }
        guard !missing.isEmpty else {
            router.say(t("Уже скачано"))
            return
        }
        let plan = DownloadPlan.Batch(missing,
                                      free: DownloadPlan.freeBytes(at: downloads.directory))
        guard plan.fits else {
            router.say(t("Не хватит места: {n}", ["n": plan.summary]))
            return
        }
        if plan.needsConfirm {
            batchOwner = .current
            batchSource = own
            batch = plan
        } else {
            startDownloads(missing)
        }
    }

    private func startDownloads(_ list: [Track]) {
        for track in list { downloads.download(track) }
        router.say(t("Скачивание: {n}", ["n": tracksCount(list.count)]))
    }

    /// «217 треков, 6 ч 51 мин» — у своих плейлистов, как на ПК; у остальных — только число.
    private var countLine: String {
        if offline.isOn { return OfflineFilter.countText(available: tracks.count, total: allTracks.count) }
        guard case .sonar = source, let own, own.durationMs > 0 else { return tracksCount(tracks.count) }
        return tracksCount(tracks.count) + ", " + PlaylistDuration.text(ms: own.durationMs)
    }

    /// Пункты меню списка сверх «Редактировать» / «Конвертировать» (на ПК — `PlaylistMenu.svelte`).
    private var menuRows: [PlaylistSheet.Row] {
        var rows: [PlaylistSheet.Row] = []
        let list = tracks
        let remoteScope = loadedRemoteScope
        if !list.isEmpty {
            let owner = ListeningSession.current
            let skipped = list.count - availableQueue.count
            let note = skipped > 0 ? excluded(skipped) : nil
            rows.append(.init(icon: .next, title: t("Следующими"), subtitle: note ?? t("Сыграют после текущего")) {
                guard owner == .current else { return }
                enqueueList(next: true)
            })
            rows.append(.init(icon: .queue, title: t("В очередь"), subtitle: note ?? t("В конец очереди")) {
                guard owner == .current else { return }
                enqueueList(next: false)
            })
            if source != .liked {
                rows.append(.init(icon: .heart, title: t("Лайкнуть все треки"), subtitle: t("Все — в Любимые")) {
                    if case .service = source, remoteScope?.isCurrent() != true { return }
                    guard owner == .current else { return }
                    let missing = list.filter { !library.isLiked($0) }
                    guard !missing.isEmpty else {
                        router.say(t("Все треки уже в Любимых"))
                        return
                    }
                    guard let added = library.addLikes(missing) else { return }
                    router.say(t("В Любимых: {count}", ["count": tracksCount(added)]))
                })
            }
            rows.append(.init(icon: .listCheck, title: t("Добавить в плейлист"), subtitle: t("Все треки списка")) {
                if case .service = source, remoteScope?.isCurrent() != true { return }
                guard owner == .current else { return }
                addAllToPlaylist = true
            })
        }
        // У проверки сета должны остаться исходные места даже без сети.
        let sourceTracks = allTracks
        if sourceTracks.count >= 2 {
            let owner = ListeningSession.current
            rows.append(.init(icon: .crossfade, title: t("Собрать сет")) {
                if case .service = source, remoteScope?.isCurrent() != true { return }
                let tracks = allTracks
                setSession = BlendSetStore.shared.start(tracks, name: title, owner: owner, service: remoteScope,
                                                       source: setSource(tracks))
            })
        }
        if let first = dupesSource {
            let owner = ListeningSession.current
            if allTracks.count > 1 {
                rows.append(.init(icon: .copy, title: t("Версии песен"), subtitle: tracksCount(allTracks.count)) {
                    guard owner == .current else { return }
                    editions = SongEditionsSheet.Request(source: first, owner: owner)
                })
            }
        }
        if let repair = repairRow { rows.append(repair) }
        // «Найти дубли» (как ПК `PlaylistMenu.svelte`): свои плейлисты и Любимые, не в офлайне (`editable`)
        if dupesSource != nil, editable, list.count >= 2 {
            rows.append(.init(icon: .copy, title: t("Найти дубли"), subtitle: t("Без сети, по названию, исполнителю и длительности")) {
                showDupes = true
            })
        }
        // совместный плейлист: владелец зовёт друга, участник может выйти (API.md «Совместные плейлисты»)
        if case let .sonar(id) = source, let own, AccountStore.shared.sessionToken != nil, !offline.isOn {
            let me = AccountStore.shared.user?.username
            if own.owned(by: me) {
                rows.append(.init(icon: .userAdd, title: t("Пригласить друга"),
                                  subtitle: own.isCollab ? t("Совместный") : t("Плейлист станет совместным")) {
                    inviteFor = id
                })
            } else if let me {
                rows.append(.init(icon: .close, title: t("Выйти из совместного плейлиста"), subtitle: own.owner.map { "@\($0)" } ?? "") {
                    leaveTarget = (id, me)
                })
            }
        }
        rows.append(.init(icon: .copy, title: t("Копировать название"), subtitle: title) {
            UIPasteboard.general.string = title
            router.say(t("Название скопировано"))
        })
        if !list.isEmpty {
            rows.append(.init(icon: .share, title: t("Экспорт"), subtitle: "M3U8, CSV, JSON") {
                showExport = true
            })
        }
        // обложка плейлиста в «Фото» (`docs/COVER_SAVE.md`): у плейлиста сервиса — его, у своего — первая из коллажа
        let cover: String? = switch source {
        case let .service(playlist): playlist.coverURL
        case .sonar: own?.covers.first
        default: nil
        }
        if CoverSaveAction.available(cover) {
            rows.append(.init(icon: .pic, title: t("Скачать обложку"), subtitle: t("В «Фото»")) {
                CoverSaveAction.run({ cover }) { router.say($0) }
            })
        }
        if source == .downloaded, !list.isEmpty {
            rows.append(.init(icon: .trash, title: t("Удалить скачанное"), subtitle: DownloadPlan.bytesText(DownloadStore.shared.totalBytes),
                              tint: Theme.danger) {
                confirmClearDownloads = true
            })
        }
        if canSaveMine, !list.isEmpty, !isRecommendation || recoSource != nil {
            let shownAction = recoAction
            rows.append(.init(icon: mineIcon, title: mineLabel,
                              subtitle: savedReco == nil ? t("Свой плейлист из этих треков") : nil) {
                saveMine(expectedReco: shownAction)
            })
        }
        switch source {
        case let .sonar(id):
            let hidden = own?.hidden ?? false
            // участник совместного плейлиста: переименовать, скрыть, удалить может только владелец (сервер откатит)
            if let own, !own.owned(by: AccountStore.shared.user?.username) { break }
            rows.append(.init(icon: .edit, title: t("Переименовать"), subtitle: title) {
                nameDraft = title
                renaming = true
            })
            rows.append(.init(icon: .eyeClosed, title: hidden ? t("Показать в «Все»") : t("Скрыть из «Все»"),
                              subtitle: hidden ? t("Снова в общей сетке Медиатеки") : t("Останется во вкладке «Плейлисты»")) {
                store.setHidden(id, !hidden)
                router.say(hidden ? t("Плейлист снова виден") : t("Плейлист скрыт из «Все»"))
            })
            // «от других» — ото всех в публичном профиле (`privacy.hidden_playlists`, как на ПК); здесь только свой плейлист
            let privateNow = HiddenPlaylists.isHidden(id)
            rows.append(.init(icon: .lock, title: privateNow ? t("Показать другим") : t("Скрыть от других")) {
                let nowHidden = HiddenPlaylists.toggle(id)
                router.say(nowHidden ? t("Плейлист скрыт от других") : t("Плейлист снова виден в профиле"))
            })
            rows.append(.init(icon: .trash, title: t("Удалить плейлист"), tint: Theme.danger) {
                confirmDelete = true
            })
        default:
            break
        }
        return rows
    }

    /// «Потянуть вниз» (COMMUNITY Э9) — у плейлиста сервиса и своего, только с сетью.
    private var canRefresh: Bool {
        guard !offline.isOn else { return false }
        return switch source {
        case .service, .sonar: true
        default: false
        }
    }

    /// Плейлист сервиса — заново мимо `URLCache`; свой — обмен синком сейчас (правки с других устройств). Старый
    /// список виден, пока не пришёл новый; не вышло — тихий тост.
    private func refresh() async {
        switch source {
        case let .service(playlist):
            guard validRemoteRoute else { return }
            do {
                guard let scope = originScope, scope.isCurrent(),
                      loadedRemoteScope == nil || loadedRemoteScope == scope else { return }
                let request = UUID()
                remoteLoadID = request
                let fresh = try await HTTP.$fresh.withValue(true) { try await MusicCore.shared.playlist(playlist.ref).tracks }
                guard scope.isCurrent(), remoteLoadID == request, !Task.isCancelled else { return }
                withAnimation(Motion.spring) {
                    loaded = fresh
                    loadedRemoteScope = scope
                    failed = nil
                }
            } catch {
                router.say(t("Не удалось обновить"))
            }
        case .sonar:
            // тост — только если не удался именно этот обмен, не старая ошибка прошлого круга
            let synced = await SyncService.shared.syncNow()
            if !synced { router.say(t("Не удалось обновить")) }
        default:
            return
        }
    }

    private func invalidateRemotePage() {
        guard case .service = source else { return }
        remoteLoadID = UUID()
        remoteInvalidated = true
        loadedRemoteScope = nil
        loaded = []
        loading = false
        addAllToPlaylist = false
        // The route may now refer to the prior account's private list; require reopening it.
        failed = t("Не удалось обновить")
    }

    private func load() async {
        // Перенесённые любимые без обложек и длины — добить лениво, текущий трек первым
        if source == .liked { TrackBackfiller.shared.fillLiked(first: engine.current?.ref) }
        guard case let .service(playlist) = source, !offline.isOn, validRemoteRoute else { return }
        guard let scope = originScope, scope.isCurrent() else { return }
        let request = UUID()
        remoteLoadID = request
        loading = true
        defer { if remoteLoadID == request { loading = false } }
        do {
            let fresh = try await MusicCore.shared.playlist(playlist.ref).tracks
            guard scope.isCurrent(), remoteLoadID == request, !Task.isCancelled else { return }
            loaded = fresh
            loadedRemoteScope = scope
            failed = nil
        } catch {
            guard scope.isCurrent(), remoteLoadID == request, !Task.isCancelled else { return }
            failed = ServiceErrorText.text(error, service: Service(ref: playlist.ref), subject: .list)
        }
    }
}

/// Лист списка (`IMG_6773`): название и число треков, капсула ▶ ⤮ ⤓, «Редактировать», «Конвертировать».
struct PlaylistSheet: View {
    let title: String
    let count: Int
    let canEdit: Bool
    let canDownload: Bool
    let play: @MainActor () -> Void
    let shuffle: @MainActor () -> Void
    let download: @MainActor () -> Void
    let edit: @MainActor () -> Void
    let convert: @MainActor () -> Void
    var rows: [Row] = []
    var hint: String?
    let menuID: UUID
    @Environment(PlaylistMenuPresenter.self) private var presenter

    /// Пункт меню сверх встроенных.
    struct Row: Identifiable {
        let id = UUID()
        let icon: IconName
        let title: String
        var subtitle: String?
        var tint: Color?
        var enabled = true
        let action: @MainActor () -> Void
    }

    /// Высота листа: шапка с капсулой и строки по ~70 pt (больше экрана — лист растягивается).
    static func height(rows: Int) -> CGFloat {
        min(330 + CGFloat(rows) * 70, 760)
    }

    var body: some View {
        ScrollView {
        VStack(alignment: .leading, spacing: 0) {
            Text(title)
                .font(.system(size: 30, weight: .semibold))
                .foregroundStyle(Theme.text)
                .lineLimit(2)
            Text(tracksCount(count))
                .font(.system(size: 17))
                .foregroundStyle(Theme.textSecondary)
                .padding(.top, 4)
            if let hint {
                Text(hint).sonarFont(.small).foregroundStyle(Theme.textSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
            IconCapsuleRow(items: [
                .init(icon: .play, label: "Слушать") { close(play) },
                .init(icon: .shuffle, label: "Перемешать") { close(shuffle) },
                .init(icon: .download, enabled: canDownload, label: "Скачать всё") { close(download) },
            ])
            .padding(.top, 34)
            VStack(spacing: 6) {
                if canEdit {
                    SheetMenuRow(icon: .listCheck, title: "Редактировать", subtitle: "Порядок и удаление треков") { close(edit) }
                }
                SheetMenuRow(icon: .transfer, title: "Конвертировать", subtitle: "На другой сервис") { close(convert) }
                ForEach(rows) { row in
                    SheetMenuRow(icon: row.icon, title: row.title, subtitle: row.subtitle, tint: row.tint, enabled: row.enabled) { close(row.action) }
                }
            }
            .padding(.top, 26)
            .padding(.horizontal, 6)
        }
        .padding(.horizontal, Theme.gutter)
        .padding(.top, 6)
        .padding(.bottom, 20)
        .background {
            GeometryReader { proxy in
                Color.clear.preference(key: PlaylistMenuContentHeight.self, value: proxy.size.height)
            }
        }
        .background(alignment: .topLeading) {
            PlaylistMenuScrollBounds()
                .frame(width: 1, height: 1)
                .accessibilityHidden(true)
        }
        }
        .scrollIndicators(.hidden)
    }

    /// Новое действие (включая следующий лист) запускается один раз, без таймера UIKit.
    private func close(_ action: @MainActor () -> Void) {
        presenter.close(id: menuID, then: action)
    }
}
