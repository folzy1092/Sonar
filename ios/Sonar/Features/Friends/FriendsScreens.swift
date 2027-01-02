import SwiftUI

/// «Друзья» (этап 4, как ПК `pages/FriendsPage.svelte`): поиск по @нику, входящие заявки, список, отправленные.
struct FriendsScreen: View {
    @Environment(Router.self) private var router
    @Environment(ChromeState.self) private var chrome
    @Environment(\.dismiss) private var dismiss
    let store: FriendsStore
    let inbox: InboxStore

    init(store: FriendsStore = .shared, inbox: InboxStore = .shared) {
        self.store = store
        self.inbox = inbox
    }
    @State private var query = ""
    @State private var found: [FriendMember] = []
    @State private var searching = false
    @State private var sent: Set<String> = []
    @State private var busy: Set<String> = []
    @State private var unavailable: String?
    @State private var retry: InboxAnswer?
    @State private var lookup = UUID()

    /// Кому «Добавить» уже не нужно: друзья, отправленные заявки, только что отправленные.
    private var known: Set<String> {
        Set((store.list ?? []).map(\.username)).union(store.outgoing.map(\.user.username)).union(sent)
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: Sp.s4) {
                PinnedBarSlot(width: nil)
                    .padding(.top, 8)
                NavigationLink {
                    MessagesScreen().toolbar(.hidden, for: .navigationBar)
                } label: {
                    SystemRow(icon: .share, title: t("Сообщения"), chevron: true)
                }
                .buttonStyle(PressableStyle(scale: 0.99))
                if OfflineFlag.isOn {
                    note(t("Друзья живут на сервере: выключи офлайн-режим, чтобы их увидеть."))
                } else if !store.available {
                    note(t("Друзья живут на сервере: без входа их не увидеть."))
                    VisualAccountEntry()
                } else {
                    TextField(t("Найти по @нику"), text: $query)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .padding(.horizontal, Sp.s4)
                        .frame(height: Ctl.m)
                        .background(Theme.raised, in: Capsule())
                    if FriendsCore.cleanNick(query).count >= 2 {
                        if found.isEmpty {
                            note(searching ? t("Ищу…") : t("Никого не нашлось"))
                        }
                        ForEach(found) { m in
                            row(m) {
                                if m.blocked == true {
                                    Text(t("В блокировке")).sonarFont(.meta).foregroundStyle(Theme.textSecondary)
                                } else if known.contains(m.username) {
                                    Text(t((store.list ?? []).contains { $0.username == m.username } ? "В друзьях" : "Запрос отправлен"))
                                        .sonarFont(.meta).foregroundStyle(Theme.textSecondary)
                                } else {
                                    pill(t("Добавить"), primary: true) {
                                        guard !busy.contains(m.username) else { return }
                                        busy.insert(m.username)
                                        let current = store.scope
                                        await act({ try await store.send(m.username) }, t("Заявка отправлена"))
                                        busy.remove(m.username)
                                        if current == store.scope, store.outgoing.contains(where: { $0.user.username == m.username }) {
                                            sent.insert(m.username)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if !store.incoming.isEmpty {
                        header(t("Заявки"), count: store.incoming.count)
                        ForEach(store.incoming) { r in
                            row(r.user) {
                                pill(t("Принять"), primary: true) { await act({ try await store.accept(r.id) }, t("Теперь вы друзья")) }
                                pill(t("Отклонить")) { await act({ try await store.decline(r.id) }) }
                            }
                        }
                    }
                    header(t("Мои друзья"), count: store.list?.count ?? 0)
                    if let list = store.list {
                        if list.isEmpty { note(t("Пока никого. Найди друга по @нику выше — он получит заявку в боте.")) }
                        ForEach(list) { f in row(f) { EmptyView() } }
                    } else {
                        note(t("Загружаю…"))
                    }
                    if !inbox.reactions.isEmpty {
                        header(t("Реакции друзей на твой трек"), count: inbox.reactions.filter { $0.readAt == nil }.count)
                        ForEach(inbox.reactions) { eventRow($0) }
                    }
                    if !inbox.suggested.isEmpty {
                        header(t("Предложили мне"), count: inbox.suggested.filter { $0.readAt == nil }.count)
                        ForEach(inbox.suggested) { eventRow($0) }
                    }
                    if !store.outgoing.isEmpty {
                        header(t("Отправленные"), count: store.outgoing.count)
                        ForEach(store.outgoing) { r in
                            row(r.user) { pill(t("Отозвать")) { await act({ try await store.decline(r.id) }) } }
                        }
                    }
                }
            }
            .padding(.horizontal, Sp.s4)
            .padding(.bottom, 120)
        }
        // «‹» и название закреплены поверх прокрутки: из длинного списка выйти, не мотая наверх
        .pinnedTopBar {
            HStack(spacing: 12) {
                CircleButton(icon: .back, label: "Назад") { dismiss() }
                HeaderTitleCapsule(title: t("Друзья"))
            }
        }
        .statusBarBackdrop(page: true)
        .onDisappear { lookup = UUID() }
        .task(id: store.scope) {
            found = []
            sent = []
            busy = []
            unavailable = nil
            retry = nil
            query = ""
            lookup = UUID()
            await store.refresh()
        }
        .task(id: FriendsCore.cleanNick(query)) {
            let q = FriendsCore.cleanNick(query)
            guard q.count >= 2 else { found = []; searching = false; return }
            found = []
            searching = true
            try? await Task.sleep(nanoseconds: 250_000_000)
            guard !Task.isCancelled else { return }
            let result = await store.search(q)
            guard !Task.isCancelled, FriendsCore.cleanNick(query) == q else { return }
            found = result
            searching = false
        }
    }

    private func header(_ title: String, count: Int) -> some View {
        HStack(spacing: Sp.s2) {
            Text(title).sonarFont(.sub)
            if count > 0 { Text("\(count)").sonarFont(.meta).monospacedDigit().foregroundStyle(Theme.textSecondary) }
        }
        .padding(.top, Sp.s3)
    }

    private func row<Actions: View>(_ m: FriendMember, @ViewBuilder actions: () -> Actions) -> some View {
        HStack(spacing: Sp.s3) {
            // ссылкой в том же стеке: экран открывают и из вкладки, и из настроек (там свой NavigationStack)
            NavigationLink {
                UserProfileScreen(username: m.username).toolbar(.hidden, for: .navigationBar)
            } label: {
                HStack(spacing: Sp.s3) {
                    FriendAvatar(member: m, size: Ctl.m)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(m.displayName.isEmpty ? m.username : m.displayName).sonarFont(.body, weight: .medium).lineLimit(1)
                        Text("@\(m.username)").sonarFont(.meta).foregroundStyle(Theme.textSecondary).lineLimit(1)
                    }
                    Spacer(minLength: 0)
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(PressableStyle(scale: 0.98))
            actions()
        }
        .foregroundStyle(Theme.text)
    }

    private func pill(_ title: String, primary: Bool = false, _ run: @escaping @MainActor () async -> Void) -> some View {
        Button { Task { await run() } } label: {
            Text(title).sonarFont(.small, weight: .semibold)
                .padding(.horizontal, Sp.s3)
                .frame(height: Ctl.s)
                .foregroundStyle(primary ? Theme.accentInk : Theme.text)
                .background(primary ? Theme.accent : Theme.raised, in: Capsule())
        }
        .buttonStyle(PressableStyle(scale: 0.95))
    }

    private func act(_ run: @escaping @MainActor () async throws -> Void, _ done: String? = nil) async {
        let scope = store.scope
        do {
            try await run()
            if let done, scope == store.scope { router.say(done) }
        } catch {
            if scope == store.scope, !(error is CancellationError) { router.say(error.localizedDescription) }
        }
    }

    private func note(_ text: String) -> some View {
        Text(text).sonarFont(.small).foregroundStyle(Theme.textSecondary).fixedSize(horizontal: false, vertical: true)
    }

    private func inspect(_ event: InboxItem) async {
        let stamp = AccountStore.shared.sessionStamp
        let token = UUID()
        lookup = token
        unavailable = nil
        retry = nil
        guard let card = event.track else { unavailable = event.id; return }
        guard inbox.currentEvent(event) != nil else { return }
        let track = await inbox.resolve(card.ref)
        guard inbox.currentEvent(event) != nil,
              token == lookup, !Task.isCancelled, stamp == AccountStore.shared.sessionStamp else { return }
        guard let track, track.ref == card.ref, track.available else { unavailable = event.id; return }
        router.showMenu(track)
    }

    private func answer(_ item: InboxItem, _ action: InboxAnswer) async {
        let scope = store.scope
        guard inbox.currentEvent(item)?.answer == nil, !inbox.answering.contains(item.id) else { return }
        do {
            try await inbox.answer(item, action)
            if unavailable == item.id && scope == store.scope {
                unavailable = nil
                retry = nil
            }
        } catch {
            guard scope == store.scope, inbox.currentEvent(item) != nil else { return }
            if let api = error as? APIError, api.code == "missing_track" {
                unavailable = item.id
                retry = action
            }
            else if !(error is CancellationError) { router.say(error.localizedDescription) }
        }
    }

    private func eventRow(_ i: InboxItem) -> some View {
        VStack(alignment: .leading, spacing: Sp.s2) {
            HStack(spacing: Sp.s3) {
                Button { Task { await inspect(i) } } label: {
                    HStack(spacing: Sp.s3) {
                        CoverImage(url: i.track?.coverURL, cornerRadius: 8).frame(width: Ctl.m, height: Ctl.m)
                        VStack(alignment: .leading, spacing: 2) {
                            Text(i.track.map { "\($0.title) — \($0.artist)" } ?? t("Объект больше недоступен"))
                                .sonarFont(.body, weight: .medium).lineLimit(2)
                            Text(i.kind == "reaction" ? i.name + " " + (i.emoji ?? "") : t("{name} предлагает", ["name": i.name]))
                                .sonarFont(.meta).foregroundStyle(Theme.textSecondary)
                        }
                        Spacer(minLength: 0)
                    }.contentShape(Rectangle())
                }.buttonStyle(.plain)
                if i.readAt == nil {
                    CircleButton(icon: .check, label: t("Отметить прочитанным") + " · " + i.name) {
                        Task { await act({ try await inbox.markRead(i) }) }
                    }
                }
            }
            if unavailable == i.id {
                HStack {
                    note(t("Объект больше недоступен"))
                    Button(t("Назад")) { unavailable = nil; retry = nil }.frame(minHeight: 44)
                    if i.track != nil && (retry == nil || i.answer == nil) {
                        Button(t("Повторить")) {
                            let action = retry
                            Task {
                                if let action { await answer(i, action) }
                                else { await inspect(i) }
                            }
                        }.frame(minHeight: 44).disabled(inbox.answering.contains(i.id))
                    }
                }
            }
            if i.kind == "suggestion", i.track != nil, unavailable != i.id {
                if let answer = i.answer {
                    note(Self.answerText(answer))
                } else {
                    HStack(spacing: Sp.s2) {
                        pill(t("Играть следом"), primary: true) { await answer(i, .next) }
                        pill(t("В очередь")) { await answer(i, .queue) }
                        pill(t("Не надо")) { await answer(i, .no) }
                    }.disabled(inbox.answering.contains(i.id))
                }
            }
        }
        .foregroundStyle(Theme.text)
    }

    static func answerText(_ a: String) -> String {
        switch a {
        case InboxAnswer.next.rawValue: t("Играет следом")
        case InboxAnswer.queue.rawValue: t("В очереди")
        default: t("Не надо")
        }
    }
}

/// Аватар друга: картинка по адресу сервера или первая буква.
struct FriendAvatar: View {
    let member: FriendMember
    var size: CGFloat = Ctl.m

    var body: some View {
        ZStack {
            Circle().fill(Theme.raised)
            if let url = member.avatarURL {
                CoverImage(url: url, cornerRadius: size / 2)
            } else {
                Text(String((member.displayName.isEmpty ? member.username : member.displayName).prefix(1)).uppercased())
                    .sonarFont(.body, weight: .bold)
                    .foregroundStyle(Theme.textSecondary)
            }
        }
        .frame(width: size, height: size)
        .clipShape(Circle())
    }
}

/// Профиль другого слушателя (как ПК `pages/UserPage.svelte`): шапка, кнопка отношения, общие друзья, «Схожесть» другу.
struct UserProfileScreen: View {
    let username: String
    var body: some View {
        // A different viewer, friend, or local visibility policy cannot reuse the previous tiles.
        let settings = SettingsStore.shared
        let scope = [username, RemoteLibraryScope.ownerKey, String(FriendsStore.shared.visibilityRevision), settings.string(HiddenPlaylists.key)] +
            ["privacy.stats", "privacy.likes", "privacy.playlists"].map { Audience.of(settings.value($0)).rawValue }
        UserProfileContent(username: username).id(scope)
    }
}

private struct UserProfileContent: View {
    let username: String
    @Environment(Router.self) private var router
    @Environment(PlaybackEngine.self) private var engine
    @Environment(ChromeState.self) private var chrome
    @Environment(\.dismiss) private var dismiss
    @Environment(OfflineMode.self) private var offline
    @State private var store = FriendsStore.shared
    @State private var relation: FriendRelation?
    @State private var profile: FriendProfile?
    @State private var profileOwner: String?
    private struct Request: Equatable {
        let username: String
        let scope: FriendsStore.Scope
        let likes: Audience
        let stats: Audience
        let offline: Bool
    }
    private var request: Request {
        Request(username: username, scope: store.scope,
                likes: Audience.of(SettingsStore.shared.value("privacy.likes")),
                stats: Audience.of(SettingsStore.shared.value("privacy.stats")), offline: offline.isOn)
    }
    @State private var loaded: Request?
    @State private var displayToken = UUID()
    @State private var editing: Request?
    @State private var taste: ServerTaste?
    @State private var failed: String?
    @State private var busy = false
    @State private var confirmRemove = false
    @State private var confirmBlock = false
    @State private var openedThread: String?
    /// Любимые сверх первых из профиля — «и ещё N» (`FriendsStore.likes`).
    @State private var extraLikes: [Track] = []
    @State private var nextLikes: Int?
    /// Сервер сказал «дальше нет» (`next == nil`) — «и ещё N» прячем, даже если `count` больше показанного.
    @State private var likesExhausted = false
    @State private var loadingLikes = false

    private var liked: [Track] {
        let first = (profile?.likes?.tracks ?? []).map(\.track)
        let seen = Set(first.map(\.ref))
        return first + extraLikes.filter { !seen.contains($0.ref) }
    }

    private var moreLikes: Int { max(0, (profile?.likes?.count ?? 0) - liked.count) }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: Sp.s4) {
                PinnedBarSlot(width: nil)
                    .padding(.top, 8)
                if offline.isOn {
                    offlineContent
                } else if loaded == request {
                    profileContents
                } else {
                    ProgressView().frame(maxWidth: .infinity, minHeight: 100)
                }
            }
            .padding(.horizontal, Sp.s4)
            .padding(.bottom, 120)
        }
        // «‹» и название закреплены поверх прокрутки: из длинного списка выйти, не мотая наверх
        .pinnedTopBar {
            HStack(spacing: 12) {
                CircleButton(icon: .back, label: "Назад") { dismiss() }
                Spacer()
            }
        }
        .statusBarBackdrop(page: true)
        .task(id: request) {
            confirmBlock = false
            confirmRemove = false
            openedThread = nil
            busy = false
            editing = nil
            await load()
        }
        .navigationDestination(isPresented: Binding(get: { openedThread != nil }, set: { if !$0 { openedThread = nil } })) {
            if let id = openedThread { ThreadScreen(threadID: id).toolbar(.hidden, for: .navigationBar) }
        }
        .confirmationDialog(t("Убрать @{name} из друзей?", ["name": username]), isPresented: $confirmRemove, titleVisibility: .visible) {
            Button(t("Убрать"), role: .destructive) {
                let approved = editing
                Task { guard approved == request else { return }; await run { try await store.remove(username) } }
            }
        }
        .confirmationDialog(t("Заблокировать @{name}? Этот человек не сможет писать тебе и звать в друзья.", ["name": username]),
                            isPresented: $confirmBlock, titleVisibility: .visible) {
            Button(t("Заблокировать"), role: .destructive) {
                let approved = editing
                Task { guard approved == request else { return }; await run { try await store.block(username) } }
            }
        } message: {
            Text(t("Если вы в одной комнате, ты выйдешь из неё. Если комнату создал ты, выйдет этот человек."))
        }
    }

    @ViewBuilder private var profileContents: some View {
        FriendAvatar(member: FriendMember(username: username, displayName: profile?.displayName ?? username,
                                          avatarURL: profile?.avatarURL), size: 96)
        HStack(spacing: 8) {
            Text(profile?.displayName.isEmpty == false ? profile!.displayName : "@\(username)").sonarFont(.h2)
            // значок подписки Sonar Deep — только если сервер прислал `deep: true` (`SonarDeep.deepBadgeText`)
            if let deepBadge = SonarDeep.deepBadgeText(nil, serverDeep: profile?.deep == true) {
                DevBadge(size: 12, label: deepBadge, hint: t("Подписка Sonar Deep"))
            }
        }
        if profile?.displayName.isEmpty == false {
            Text("@\(username)").sonarFont(.small).foregroundStyle(Theme.textSecondary)
        }
        if let np = profile?.nowPlaying {
            // «Сейчас слушает» — тап включает этот трек (FIXES Э5в §1); без ref играть нечего — без кнопки
            Button { if let track = np.track { engine.play([track], at: 0, context: np.title, tapped: true) } } label: {
                HStack(spacing: Sp.s3) {
                    CoverImage(url: np.coverURL, cornerRadius: 8).frame(width: 44, height: 44)
                    VStack(alignment: .leading, spacing: 1) {
                        Text(t("Сейчас слушает")).sonarFont(.meta).foregroundStyle(Theme.accent)
                        Text(np.title).sonarFont(.small, weight: .medium).foregroundStyle(Theme.text).lineLimit(1)
                        Text(np.artist).sonarFont(.meta).foregroundStyle(Theme.textSecondary).lineLimit(1)
                    }
                    Spacer(minLength: 0)
                    if np.track != nil { SonarIcon(.play, size: 18).foregroundStyle(Theme.textTertiary) }
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(PressableStyle(scale: 0.98))
            .disabled(np.track == nil)
            if relation?.relation == .friend, !offline.isOn, let track = np.track {
                FriendReactRow(username: username, track: track)
            }
        }
        if let failed {
            Text(failed).sonarFont(.small).foregroundStyle(Theme.textSecondary)
        }
        if let button = FriendsCore.button(relation) {
            Button { Task { await press(button) } } label: {
                Text(t(button.label)).sonarFont(.body, weight: .semibold)
                    .padding(.horizontal, Sp.s5)
                    .frame(height: Ctl.l)
                    .foregroundStyle(button.primary ? Theme.accentInk : Theme.text)
                    .background(button.primary ? Theme.accent : Theme.raised, in: Capsule())
            }
            .buttonStyle(PressableStyle(scale: 0.96))
            .disabled(button.action == nil || busy)
        }
        if relation?.relation == .friend {
            Button {
                Task {
                    let approved = loaded
                    guard approved == request else { return }
                    do {
                        let id = try await DMStore.shared.open(username)
                        if request == approved { openedThread = id }
                    } catch {
                        if request == approved && !(error is CancellationError) { router.say(error.localizedDescription) }
                    }
                }
            } label: {
                Text(t("Написать")).sonarFont(.body, weight: .semibold)
                    .padding(.horizontal, Sp.s5).frame(height: Ctl.l)
                    .foregroundStyle(Theme.text).background(Theme.raised, in: Capsule())
            }
            .buttonStyle(PressableStyle(scale: 0.96))
            if !offline.isOn, let profile { DuoMixButton(username: username, profile: profile) }
        }
        if let mutual = relation?.mutual, mutual > 0 {
            Text(tn(mutual, "{n} общий друг", "{n} общих друга", "{n} общих друзей").replacingOccurrences(of: "{n}", with: "\(mutual)"))
                .sonarFont(.meta).foregroundStyle(Theme.textSecondary)
        }
        if profileOwner == RemoteLibraryScope.ownerKey, !offline.isOn, let taste {
            VStack(alignment: .leading, spacing: Sp.s2) {
                Text(t("Схожесть")).sonarFont(.sub)
                Text("\(taste.percent)%").sonarFont(.display).monospacedDigit()
                if !taste.artists.isEmpty {
                    Text(t("Общие исполнители")).sonarFont(.sub)
                    artistShelf(Array(taste.artists.prefix(8)))
                }
                if !taste.tracks.isEmpty {
                    Text(t("Общие треки")).sonarFont(.sub)
                    let songs = taste.songs
                    ForEach(songs.indices, id: \.self) { i in
                        TrackRow(track: songs[i], playing: engine.current?.ref == songs[i].ref) {
                            guard request == loaded else { return }
                            engine.play(songs, at: i, context: t("Общие треки"), tapped: true)
                        }
                    }
                }
            }
            .padding(Sp.s4)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(Theme.raised, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
        }
        if let f = profile?.friends, !f.users.isEmpty {
            VStack(alignment: .leading, spacing: Sp.s2) {
                Text("\(t("Друзья")) · \(f.count)").sonarFont(.sub)
                HStack(spacing: Sp.s2) {
                    ForEach(f.users) { u in
                        Button { router.push(.user(username: u.username), on: chrome.tab, chrome: chrome) } label: {
                            FriendAvatar(member: u, size: Ctl.l)
                        }
                        .buttonStyle(PressableStyle(scale: 0.94))
                        .accessibilityLabel("@\(u.username)")
                    }
                }
            }
        }
        likesSection
        playlistsSection
        artistsSection
        if let r = relation?.relation, r != .blocked, r != .me {
            Button(t("Заблокировать")) { editing = request; confirmBlock = true }
                .sonarFont(.small)
                .foregroundStyle(Theme.danger)
        }
    }

    @ViewBuilder private var offlineContent: some View {
        Text(t("Нет доступа к сети: включён офлайн-режим")).sonarFont(.small).foregroundStyle(Theme.textSecondary)
        if profileOwner == RemoteLibraryScope.ownerKey, let taste, !taste.artists.isEmpty {
            Text(t("Общие исполнители")).sonarFont(.sub)
            artistShelf(Array(taste.artists.prefix(8)))
        }
        artistsSection
    }

    // MARK: разделы профиля — всё, что видно, нажимается (FIXES Э5в §1, NOT_AI №28)

    @ViewBuilder private var likesSection: some View {
        let list = liked
        if !list.isEmpty {
            VStack(alignment: .leading, spacing: Sp.s2) {
                Text("\(t("Любимые")) · \(profile?.likes?.count ?? list.count)").sonarFont(.sub)
                LazyVStack(spacing: 0) {
                    ForEach(Array(list.enumerated()), id: \.element.ref) { index, track in
                        TrackRow(track: track, playing: engine.current?.ref == track.ref) {
                            engine.play(list, at: index, context: t("Любимые {name}", ["name": "@\(username)"]), tapped: true)
                        }
                        .coverPrefetch(list, from: index)
                    }
                }
                if moreLikes > 0, !likesExhausted, !offline.isOn {
                    Button { Task { await loadMoreLikes() } } label: {
                        Text(t("и ещё {n}", ["n": tracksCount(moreLikes)]))
                            .sonarFont(.small, weight: .semibold)
                            .foregroundStyle(Theme.text)
                            .padding(.horizontal, Sp.s4)
                            .frame(height: Ctl.s)
                            .background(Theme.plate, in: Capsule())
                    }
                    .buttonStyle(PressableStyle(scale: 0.96))
                    .disabled(loadingLikes)
                }
            }
        }
    }

    @ViewBuilder private var playlistsSection: some View {
        if let lists = profile?.playlists, !lists.isEmpty {
            VStack(alignment: .leading, spacing: Sp.s2) {
                Text("\(t("Плейлисты")) · \(profile?.playlistCount ?? lists.count)").sonarFont(.sub)
                ForEach(lists) { pl in
                    Button {
                        router.push(.sharedList(code: "@\(username)/\(pl.id)"), on: chrome.tab, chrome: chrome)
                    } label: {
                        HStack(spacing: Sp.s3) {
                            CoverImage(url: pl.covers.first, cornerRadius: 8).frame(width: Ctl.l, height: Ctl.l)
                            VStack(alignment: .leading, spacing: 1) {
                                Text(pl.name).sonarFont(.body, weight: .medium).foregroundStyle(Theme.text).lineLimit(1)
                                Text(tracksCount(pl.trackCount)).sonarFont(.meta).foregroundStyle(Theme.textSecondary)
                            }
                            Spacer(minLength: 0)
                            SonarIcon(.chevronRight, size: 16).foregroundStyle(Theme.textTertiary)
                        }
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(PressableStyle(scale: 0.98))
                }
            }
        }
    }

    @ViewBuilder private var artistsSection: some View {
        if profileOwner == RemoteLibraryScope.ownerKey, let artists = profile?.topArtists, !artists.isEmpty {
            VStack(alignment: .leading, spacing: Sp.s2) {
                Text(t("Чаще всего слушает")).sonarFont(.sub)
                artistShelf(artists)
            }
        }
    }

    private func artistShelf(_ artists: [FriendProfile.TopArtist]) -> some View {
        ScrollView(.horizontal) {
            HStack(alignment: .top, spacing: Sp.s4) {
                ForEach(artists, id: \.name) { artist in
                    Button { openArtist(artist) } label: { artistTile(artist) }
                        .buttonStyle(PressableStyle(scale: 0.96))
                        .accessibilityLabel(artist.name)
                        .disabled(offline.isOn)
                }
            }
        }
        .scrollIndicators(.hidden)
    }

    /// Есть ref — страница исполнителя; нет — поиск по имени (как ПК).
    private func openArtist(_ artist: FriendProfile.TopArtist) {
        guard !offline.isOn, profileOwner == RemoteLibraryScope.ownerKey else { return }
        if let ref = artist.verifiedRef {
            router.push(.artist(ref: ref, name: artist.name), on: chrome.tab, chrome: chrome)
        } else {
            router.requestSearch(artist.name)
            chrome.select(.search)
        }
    }

    private func artistTile(_ artist: FriendProfile.TopArtist) -> some View {
        VStack(spacing: Sp.s1) {
            FriendArtistPortrait(artist: artist, owner: profileOwner, offline: offline.isOn)
                .id(artist).frame(width: 72, height: 72)
            Text(artist.name).sonarFont(.small, weight: .medium).foregroundStyle(Theme.text).lineLimit(1)
        }
        .frame(width: 84)
    }

    private func tracksCount(_ n: Int) -> String {
        "\(n) " + tn(n, "трек", "трека", "треков")
    }

    private func loadMoreLikes() async {
        guard !loadingLikes, loaded == request else { return }
        let token = displayToken
        loadingLikes = true
        defer { if displayToken == token { loadingLikes = false } }
        do {
            let page = try await store.likes(username, after: nextLikes ?? liked.count)
            guard loaded == request, token == displayToken else { return }
            let seen = Set(liked.map(\.ref))
            extraLikes += page.tracks.map(\.track).filter { !seen.contains($0.ref) }
            nextLikes = page.next
            likesExhausted = page.next == nil
        } catch {
            guard loaded == request, token == displayToken else { return }
            if let api = error as? APIError, [403, 404].contains(api.status) { await load() }
            else { router.say(error.localizedDescription) }
        }
    }

    private func load() async {
        let start = request, token = UUID()
        displayToken = token
        loaded = nil
        guard !start.offline else { return }
        profileOwner = nil
        profile = nil
        failed = nil
        relation = nil
        taste = nil
        extraLikes = []
        loadingLikes = false
        nextLikes = nil
        likesExhausted = false
        guard FriendsCore.validNick(username) else {
            failed = t("Такого пользователя нет")
            loaded = start
            return
        }
        let owner = RemoteLibraryScope.ownerKey
        func current() -> Bool {
            !Task.isCancelled && start == request && displayToken == token && owner == RemoteLibraryScope.ownerKey
        }
        let result = await store.profile(username)
        guard current() else { return }
        do {
            let state = try await store.relation(username)
            guard current() else { return }
            if state.relation == .friend, result != nil, start.likes != .nobody || start.stats != .nobody {
                let match = await store.taste(username)
                guard current() else { return }
                taste = match?.visible(likes: start.likes, stats: start.stats)
            }
            relation = state
            if state.relation != .blocked {
                profileOwner = owner
                profile = result
            }
        } catch {
            guard current() else { return }
            // Без подтверждения отношений оставляем только разрешённую публичную карточку.
            profile = result
            failed = error.localizedDescription
        }
        loaded = start
    }

    private func press(_ button: RelationButton) async {
        switch button.action {
        case .send?: await run { try await store.send(username) }
        case .cancel?: if let id = relation?.requestID { await run { try await store.decline(id) } }
        case .accept?: if let id = relation?.requestID { await run { try await store.accept(id) } }
        case .remove?: editing = request; confirmRemove = true
        case .unblock?: await run { try await store.unblock(username) }
        case nil: break
        }
    }

    private func run(_ action: @escaping @MainActor () async throws -> Void) async {
        let start = request
        guard start == loaded, !busy else { return }
        busy = true
        defer { if start == request { busy = false } }
        do {
            try await action()
            if start == request { await load() }
        } catch {
            if start == request, !(error is CancellationError) { router.say(error.localizedDescription) }
        }
    }
}

/// «Сейчас слушают друзья» на Главной: тап — тот же трек с той же секунды. Никто не играет — полоски нет.
struct FriendsNowStrip: View {
    @Environment(PlaybackEngine.self) private var engine
    @Environment(Router.self) private var router
    @Environment(ChromeState.self) private var chrome
    @Environment(\.scenePhase) private var scenePhase
    @State private var store = FriendsStore.shared

    /// Опрос — только пока Sonar на экране и открыта Главная (вкладки живут все разом, а музыка держит приложение в фоне).
    private var polling: Bool { scenePhase == .active && chrome.tab == .home }

    var body: some View {
        let playing = store.now.filter { $0.nowPlaying != nil }
        // настоящий контейнер (не пустой Group): иначе `.task` не на чем запустить, пока список пуст
        VStack(alignment: .leading, spacing: 0) {
            if !playing.isEmpty {
                VStack(alignment: .leading, spacing: Sp.s3) {
                    HStack {
                        SectionTitle(t("Сейчас слушают друзья"))
                        Spacer()
                        Button(t("Все друзья")) { router.push(.friends, on: chrome.tab, chrome: chrome) }
                            .sonarFont(.meta, weight: .semibold)
                            .foregroundStyle(Theme.textSecondary)
                    }
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: Sp.s3) {
                            ForEach(playing) { f in
                                Button { join(f) } label: { card(f) }
                                    .buttonStyle(PressableStyle(scale: 0.97))
                            }
                        }
                    }
                }
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .task(id: polling) {
            guard polling else { return }
            while !Task.isCancelled {
                await store.loadNow()
                try? await Task.sleep(nanoseconds: UInt64(FriendsStore.nowEvery * 1_000_000_000))
            }
        }
    }

    private func card(_ f: FriendNow) -> some View {
        HStack(spacing: Sp.s3) {
            CoverImage(url: f.nowPlaying?.coverURL, cornerRadius: 8).frame(width: 48, height: 48)
            VStack(alignment: .leading, spacing: 1) {
                Text(f.user.displayName).sonarFont(.meta, weight: .semibold).foregroundStyle(Theme.accent).lineLimit(1)
                Text(f.nowPlaying?.title ?? "").sonarFont(.small).foregroundStyle(Theme.text).lineLimit(1)
                Text(f.nowPlaying?.artist ?? "").sonarFont(.meta).foregroundStyle(Theme.textSecondary).lineLimit(1)
            }
            .frame(width: 150, alignment: .leading)
        }
        .padding(Sp.s2)
        .background(Theme.raised, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
    }

    private func join(_ f: FriendNow) {
        guard let np = f.nowPlaying else { return }
        let track = Track(ref: np.ref, title: np.title, artist: np.artist, artists: [], album: nil,
                          durationMs: np.durationMs ?? 0, coverURL: np.coverURL, url: nil, explicit: false, available: true)
        engine.play([track], at: 0, context: "friend:\(f.user.username)")
        // перемотка — когда трек загрузился (до этого длина 0 и `seek` прижмёт позицию к нулю); секунда считается на тот момент
        Task { @MainActor in
            for _ in 0 ..< 60 where engine.duration <= 0 { try? await Task.sleep(nanoseconds: 100_000_000) }
            let elapsed = Int64(Date().timeIntervalSince(store.receivedAt) * 1000)
            engine.seek(to: Double(FriendsCore.livePosition(np, serverNow: store.serverNow, elapsedMs: elapsed)) / 1000)
        }
    }
}

/// Для `.sheet(item:)`: id своего плейлиста.
struct InviteTarget: Identifiable {
    let id: String
}

/// «Пригласить друга» в свой плейлист (как ПК `PlaylistMenu` «Пригласить друга»): друзья, кого ещё нет в составе.
struct InviteFriendSheet: View {
    let playlistID: String
    let already: Set<String>
    let done: @MainActor (String) -> Void
    @State private var store = FriendsStore.shared

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: Sp.s3) {
                Text(t("Пригласить друга")).sonarFont(.sub)
                let list = (store.list ?? []).filter { !already.contains($0.username) }
                if store.list == nil {
                    Text(t("Загружаю…")).sonarFont(.small).foregroundStyle(Theme.textSecondary)
                } else if list.isEmpty {
                    Text(t("Некого звать: добавь друзей в «Друзьях»")).sonarFont(.small).foregroundStyle(Theme.textSecondary)
                }
                ForEach(list) { f in
                    Button {
                        Task {
                            do {
                                try await CollabClient.invite(playlistID, username: f.username)
                                done(t("@{name} теперь в плейлисте", ["name": f.username]))
                            } catch {
                                done(error.localizedDescription)
                            }
                        }
                    } label: {
                        HStack(spacing: Sp.s3) {
                            FriendAvatar(member: f, size: Ctl.m)
                            Text(f.displayName.isEmpty ? f.username : f.displayName).sonarFont(.body, weight: .medium)
                            Spacer()
                            Text("@\(f.username)").sonarFont(.meta).foregroundStyle(Theme.textSecondary)
                        }
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(PressableStyle(scale: 0.98))
                    .foregroundStyle(Theme.text)
                }
            }
            .padding(Sp.s5)
        }
        .task { await store.refresh() }
    }
}
