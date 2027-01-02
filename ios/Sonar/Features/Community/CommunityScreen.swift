import SwiftUI

/// «Сообщество» (COMMUNITY Э6, как ПК `pages/CommunityPage.svelte`): кто из друзей играет сейчас, чаты (групповые сверху,
/// потом личные), таблица «Слушатели» (Неделя · Месяц · Всё время, Друзья · Весь Sonar, своя строка внизу), чарты Sonar и
/// популярные открытые плейлисты. Без входа, в офлайне или без сервера — одна заглушка. Вход — карточкой на Главной.
struct CommunityScreen: View {
    @Environment(\.dismiss) private var dismiss
    @Environment(Router.self) private var router
    @Environment(ChromeState.self) private var chrome
    @Environment(PlaybackEngine.self) private var engine
    @State private var store = CommunityStore.shared
    @State private var groups = GroupsStore.shared
    @State private var dm = DMStore.shared
    @State private var friends = FriendsStore.shared
    @State private var home = HomeServerStore.shared
    @State private var period: CommunityPeriod = .week
    @State private var scope: CommunityScope = .all
    @State private var more = false

    private var limit: Int { more ? CommunityCore.topMore : CommunityCore.top }
    private var shown: CommunityStore.Loaded? {
        store.listeners?.key == store.key(period, scope, limit) ? store.listeners : nil
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: Sp.s6) {
                // «‹» и название — в закреплённой панели (`pinnedTopBar` ниже); здесь место под неё и подпись
                PinnedBarSlot(width: nil)
                    .padding(.top, 8)
                Text(t("Друзья, чаты и то, что слушают в Sonar")).sonarFont(.meta).foregroundStyle(Theme.textSecondary)
                    .lineLimit(2)
                    .padding(.top, -Sp.s3)
                if !store.available {
                    Text(OfflineFlag.isOn ? t("Включён офлайн-режим: «Сообщество» появится, когда вернётся сеть.")
                                          : t("Друзья, чаты и слушатели живут на сервере Sonar. Войди в аккаунт."))
                        .sonarFont(.small).foregroundStyle(Theme.textSecondary)
                    VisualAccountEntry()
                } else {
                    nowSection
                    chatsSection
                    listenersSection
                    chartsSection
                    playlistsSection
                }
            }
            .padding(.horizontal, Sp.gutter)
            .padding(.bottom, BottomChrome.nestedListInset)
        }
        // «‹» и название закреплены поверх прокрутки: из длинного списка выйти, не мотая наверх
        .pinnedTopBar {
            HStack(spacing: 12) {
                CircleButton(icon: .back, label: "Назад") { dismiss() }
                HeaderTitleCapsule(title: t("Сообщество"))
            }
        }
        .pageBackground()
        .statusBarBackdrop(page: true)
        .task(id: "\(period.rawValue)|\(scope.rawValue)|\(limit)") {
            await store.loadListeners(period, scope, limit: limit)
        }
        .task {
            // разделы независимы — грузятся вместе, а не цепочкой (на плохой сети цепочка из 15-секундных ожиданий)
            let (s, g, f, h, d) = (store, groups, friends, home, dm)
            let needCharts = h.charts == nil, needDM = !d.loaded
            await withTaskGroup(of: Void.self) { group in
                group.addTask { await s.loadPlaylists() }
                group.addTask { await g.load() }
                group.addTask { await f.loadNow() }
                if needCharts { group.addTask { await h.load() } }
                if needDM { group.addTask { await d.load() } }
            }
        }
    }

    /// Сторона карточки полки — как у полок Главной (3 × Ctl.l − Sp.s1).
    private static let cardSide: CGFloat = Ctl.l * 3 - Sp.s1
    /// Толщина полосы доли в строке «Слушателей» (3 pt, как на ПК).
    private static let barThickness: CGFloat = 3

    // MARK: - Сейчас

    @ViewBuilder private var nowSection: some View {
        let playing = friends.now.filter { $0.nowPlaying != nil }
        VStack(alignment: .leading, spacing: Sp.s3) {
            SectionTitle(t("Сейчас"), trailing: (t("Все друзья"), { router.push(.friends, on: chrome.tab, chrome: chrome) }))
            if playing.isEmpty {
                Text(t("Из друзей сейчас никто не слушает, или они прячут, что играет.")).sonarFont(.small).foregroundStyle(Theme.textSecondary)
            } else {
                ForEach(playing) { f in
                    Button { join(f) } label: {
                        HStack(spacing: Sp.s3) {
                            CoverImage(url: f.nowPlaying?.coverURL, cornerRadius: Sp.s2).frame(width: Ctl.l, height: Ctl.l)
                            VStack(alignment: .leading, spacing: 1) {
                                Text(f.user.displayName).sonarFont(.small, weight: .semibold).foregroundStyle(Theme.text).lineLimit(1)
                                Text("\(f.nowPlaying?.title ?? "") · \(f.nowPlaying?.artist ?? "")").sonarFont(.meta)
                                    .foregroundStyle(Theme.textSecondary).lineLimit(1)
                            }
                            Spacer(minLength: 0)
                            SonarIcon(.waveLine, size: 18).foregroundStyle(Theme.accent)
                        }
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(PressableStyle(scale: 0.98))
                    .accessibilityLabel(t("Слушать вместе с {name} с той же секунды", ["name": f.user.displayName]))
                }
            }
        }
    }

    private func join(_ f: FriendNow) {
        guard let np = f.nowPlaying else { return }
        let track = Track(ref: np.ref, title: np.title, artist: np.artist, artists: [], album: nil,
                          durationMs: np.durationMs ?? 0, coverURL: np.coverURL, url: nil, explicit: false, available: true)
        engine.play([track], at: 0, context: "friend:\(f.user.username)")
        Task { @MainActor in
            for _ in 0 ..< 60 where engine.current?.ref == np.ref && (engine.isLoading || !engine.isPlaying) {
                try? await Task.sleep(nanoseconds: 100_000_000)
            }
            guard engine.current?.ref == np.ref else { return }
            let elapsed = Int64(Date().timeIntervalSince(friends.receivedAt) * 1000)
            engine.seek(to: Double(FriendsCore.livePosition(np, serverNow: friends.serverNow, elapsedMs: elapsed)) / 1000)
        }
    }

    // MARK: - Чаты

    private var chatsSection: some View {
        VStack(alignment: .leading, spacing: Sp.s3) {
            SectionTitle(t("Чаты"))
            if groups.stale {
                // сервер не ответил: ниже последние известные групповые чаты из кэша
                Text(t("Нет связи. Показаны последние известные чаты")).sonarFont(.meta).foregroundStyle(Theme.textTertiary)
            }
            ForEach(groups.chats) { g in
                NavigationLink {
                    GroupChatScreen(chat: g.id).toolbar(.hidden, for: .navigationBar)
                } label: {
                    let preview = groupPreview(g)
                    chatRow(icon: true, title: t(g.id.title), preview: preview.text, unread: groups.unread(g.id), name: g.id.title,
                            previewIcon: preview.icon)
                }
                .buttonStyle(PressableStyle(scale: 0.98))
            }
            ForEach(Array(dm.threads.prefix(5))) { th in
                NavigationLink {
                    ThreadScreen(threadID: th.id).toolbar(.hidden, for: .navigationBar)
                } label: {
                    let name = th.peer.flatMap { dm.names[$0] } ?? th.peer ?? t("Чат комнаты")
                    let last = DMCore.timeline(dm.messages, thread: th.id).last
                    chatRow(icon: false, title: name, preview: last.map { $0.deleted ? t("Сообщение удалено") : ($0.text.isEmpty ? t("Трек") : $0.text) } ?? "",
                            unread: dm.unread(th), name: name,
                            previewIcon: last.map { !$0.deleted && $0.text.isEmpty } == true ? .music : nil)
                }
                .buttonStyle(PressableStyle(scale: 0.98))
            }
            if groups.chats.isEmpty && dm.threads.isEmpty {
                Text(t("Открой профиль друга и нажми «Написать». Там же можно кинуть трек.")).sonarFont(.small).foregroundStyle(Theme.textSecondary)
            }
        }
    }

    private func groupPreview(_ g: GroupChat) -> (text: String, icon: IconName?) {
        let last = groups.messages.last { $0.threadID == GroupsCore.thread(g.id) } ?? g.last
        guard let last else { return (t("Пока пусто"), nil) }
        if last.deleted { return (t("Сообщение удалено"), nil) }
        let who = last.from == groups.me ? t("Ты") : groups.name(last.from)
        let trackOnly = last.text.isEmpty
        return ("\(who): \(trackOnly ? t("Трек") : last.text)", trackOnly ? .music : nil)
    }

    private func chatRow(icon: Bool, title: String, preview: String, unread: Int, name: String,
                         previewIcon: IconName? = nil) -> some View {
        HStack(spacing: Sp.s3) {
            if icon {
                SonarIcon(.globe, size: 18).foregroundStyle(Theme.accent)
                    .frame(width: Ctl.m, height: Ctl.m).background(Theme.accent.opacity(0.18), in: Circle())
            } else {
                FriendAvatar(member: FriendMember(username: name, displayName: name, avatarURL: nil), size: Ctl.m)
            }
            VStack(alignment: .leading, spacing: 3) {
                Text(title).sonarFont(.body, weight: .semibold).foregroundStyle(Theme.text).lineLimit(1)
                HStack(spacing: 4) {
                    if let previewIcon {
                        SonarIcon(previewIcon, size: 13)
                    }
                    Text(preview).sonarFont(.meta).lineLimit(1)
                }
                .foregroundStyle(Theme.textSecondary)
            }
            Spacer(minLength: 0)
            if unread > 0 {
                Text("\(unread)").sonarFont(.meta, weight: .bold).monospacedDigit()
                    .padding(.horizontal, Sp.s2).frame(minHeight: Sp.s5)
                    .foregroundStyle(Theme.accentInk).background(Theme.accent, in: Capsule())
            }
        }
        // каждая строка — своя плашка с воздухом внутри, а не аватарки вплотную друг к другу
        .padding(.horizontal, Sp.s3)
        .padding(.vertical, Sp.s2 + 2)
        .background(Theme.raised, in: RoundedRectangle(cornerRadius: Sp.s4, style: .continuous))
        .contentShape(Rectangle())
    }

    // MARK: - Слушатели

    private var listenersSection: some View {
        VStack(alignment: .leading, spacing: Sp.s3) {
            SectionTitle(t("Слушатели"))
            Picker(t("Период"), selection: $period) {
                ForEach(CommunityPeriod.allCases, id: \.self) { Text(t($0.title)).tag($0) }
            }
            .pickerStyle(.segmented)
            Picker(t("Кто"), selection: $scope) {
                ForEach(CommunityScope.allCases, id: \.self) { Text(t($0.title)).tag($0) }
            }
            .pickerStyle(.segmented)
            if let data = shown?.data, !data.items.isEmpty {
                let rows = Array(data.items.prefix(limit))
                let top = rows.first?.hours ?? 0
                VStack(spacing: Sp.s1) {
                    ForEach(rows) { r in
                        Button { router.push(.user(username: r.user.username), on: chrome.tab, chrome: chrome) } label: {
                            listenerRow(pos: r.pos, name: r.user.displayName, avatar: r.user.avatarURL, deep: r.user.deep,
                                        hours: r.hours, plays: r.plays, share: CommunityCore.share(r.hours, top: top),
                                        mine: r.user.username == store.me)
                        }
                        .buttonStyle(PressableStyle(scale: 0.99))
                    }
                }
                if let mine = CommunityCore.ownFooter(data, me: store.me, shown: limit) {
                    Divider().overlay(Theme.textTertiary.opacity(0.3))
                    listenerRow(pos: mine.pos, name: t("Ты"), avatar: nil, deep: false, hours: mine.hours, plays: mine.plays, share: nil, mine: true)
                }
                if data.items.count >= CommunityCore.top && !more {
                    Button(t("Показать до {n}", ["n": "\(CommunityCore.topMore)"])) { more = true }
                        .sonarFont(.small, weight: .semibold).foregroundStyle(Theme.textSecondary)
                }
            } else if shown?.failed == true {
                Text(t("Сервер не ответил, попробуй позже.")).sonarFont(.small).foregroundStyle(Theme.textSecondary)
            } else if shown != nil {
                Text(scope == .friends ? t("Друзья за этот период ничего не слушали, или они прячут статистику.") : t("За этот период пусто."))
                    .sonarFont(.small).foregroundStyle(Theme.textSecondary)
            } else {
                SkeletonLines()
            }
        }
    }

    private func listenerRow(pos: Int, name: String, avatar: String?, deep: Bool, hours: Double, plays: Int, share: Double?, mine: Bool) -> some View {
        HStack(spacing: Sp.s3) {
            Text("\(pos)").sonarFont(.small, weight: .bold).monospacedDigit()
                .foregroundStyle(pos <= 3 ? Theme.accent : Theme.textSecondary)
                .frame(width: Sp.s5, alignment: .trailing)
            FriendAvatar(member: FriendMember(username: name, displayName: name, avatarURL: avatar), size: Ctl.s)
            HStack(spacing: Sp.s1) {
                Text(name).sonarFont(.body, weight: .semibold).foregroundStyle(Theme.text).lineLimit(1)
                if deep {
                    Text("Deep").sonarFont(.meta, weight: .bold).foregroundStyle(Theme.accent)
                        .padding(.horizontal, Sp.s1)
                        .overlay(RoundedRectangle(cornerRadius: Sp.s1).stroke(Theme.accent.opacity(0.5)))
                }
            }
            Spacer(minLength: 0)
            VStack(alignment: .trailing, spacing: 0) {
                Text(t("{n} ч", ["n": CommunityCore.hoursLabel(hours, locale: currentLang().locale)])).sonarFont(.small, weight: .bold).monospacedDigit()
                    .foregroundStyle(Theme.text)
                Text("\(plays) \(tn(plays, "прослушивание", "прослушивания", "прослушиваний"))").sonarFont(.meta)
                    .foregroundStyle(Theme.textSecondary)
            }
        }
        .padding(Sp.s2)
        .background {
            // плашка строки — всегда целиком, со своим скруглением (у своей строки внизу плашки нет, как на ПК)
            if share != nil {
                RoundedRectangle(cornerRadius: Sp.s3, style: .continuous).fill(Theme.accent.opacity(0.06))
            }
        }
        .overlay(alignment: .bottomLeading) {
            // доля часов от лидера — отдельная тонкая полоса внизу строки, скруглена со всех сторон; у короткой доли
            // ширина не меньше двух радиусов, поэтому не обрезается и не превращается в «каплю» (как `.lrow::after` на ПК)
            if let share {
                GeometryReader { geo in
                    Capsule()
                        .fill(Theme.accent.opacity(0.55))
                        .frame(width: CommunityCore.barWidth(share: share, available: geo.size.width, thickness: Self.barThickness),
                               height: Self.barThickness)
                        .frame(maxHeight: .infinity, alignment: .bottom)
                        .animation(Motion.quick, value: share)
                }
                .padding(.horizontal, Sp.s2)
                .padding(.bottom, Self.barThickness)
                .allowsHitTesting(false)
            }
        }
        .overlay {
            if mine { RoundedRectangle(cornerRadius: Sp.s3, style: .continuous).stroke(Theme.accent.opacity(0.45)) }
        }
        .contentShape(Rectangle())
    }

    // MARK: - Чарты и плейлисты

    @ViewBuilder private var chartsSection: some View {
        if let c = home.charts, !(c.week.isEmpty && c.rising.isEmpty && c.fresh.isEmpty) {
            VStack(alignment: .leading, spacing: Sp.s3) {
                SectionTitle(t("Чарты Sonar"))
                chartColumn(t("Топ недели"), c.week)
                chartColumn(t("Растут"), c.rising)
                chartColumn(t("Новое в Sonar"), c.fresh)
            }
        }
    }

    @ViewBuilder private func chartColumn(_ title: String, _ list: [ChartTrack]) -> some View {
        if !list.isEmpty {
            VStack(alignment: .leading, spacing: Sp.s1) {
                Text(title).sonarFont(.small, weight: .semibold).foregroundStyle(Theme.textSecondary)
                ForEach(Array(list.prefix(5).enumerated()), id: \.element.ref) { i, tr in
                    Button { engine.play(list.map(\.track), at: i, context: title) } label: {
                        HStack(spacing: Sp.s3) {
                            Text("\(i + 1)").sonarFont(.small).monospacedDigit().foregroundStyle(Theme.textSecondary).frame(width: Sp.s4)
                            CoverImage(url: tr.coverURL, cornerRadius: Sp.s1).frame(width: Ctl.s + Sp.s1, height: Ctl.s + Sp.s1)
                            VStack(alignment: .leading, spacing: 0) {
                                Text(tr.title).sonarFont(.small, weight: .semibold).foregroundStyle(Theme.text).lineLimit(1)
                                Text(tr.artist).sonarFont(.meta).foregroundStyle(Theme.textSecondary).lineLimit(1)
                            }
                            Spacer(minLength: 0)
                        }
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(PressableStyle(scale: 0.98))
                }
            }
        }
    }

    @ViewBuilder private var playlistsSection: some View {
        if let list = store.playlists, !list.isEmpty {
            VStack(alignment: .leading, spacing: Sp.s3) {
                SectionTitle(t("Популярные плейлисты"))
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(alignment: .top, spacing: Sp.s3) {
                        ForEach(list) { p in
                            Button { router.push(.sharedList(code: p.code), on: chrome.tab, chrome: chrome) } label: {
                                VStack(alignment: .leading, spacing: Sp.s1) {
                                    CoverImage(url: p.covers.first, cornerRadius: Sp.s3).frame(width: Self.cardSide, height: Self.cardSide)
                                    Text(p.title).sonarFont(.small, weight: .semibold).foregroundStyle(Theme.text).lineLimit(1)
                                    Text(p.owner.map { "@\($0.username)" } ?? "").sonarFont(.meta).foregroundStyle(Theme.textSecondary).lineLimit(1)
                                    if p.opens > 0 || p.saves > 0 {
                                        Text(t("открыли {o} · сохранили {s}", ["o": "\(p.opens)", "s": "\(p.saves)"]))
                                            .sonarFont(.meta).foregroundStyle(Theme.textTertiary).lineLimit(1)
                                    }
                                }
                                .frame(width: Self.cardSide, alignment: .leading)
                            }
                            .buttonStyle(PressableStyle(scale: 0.97))
                        }
                    }
                }
            }
        }
    }
}

/// Вход в «Сообществе» на Главной (таб-бар не раздуваем — COMMUNITY Э6): только с аккаунтом и сетью; непрочитанные чатов —
/// счётчиком справа.
struct CommunityEntry: View {
    @Environment(Router.self) private var router
    @Environment(ChromeState.self) private var chrome
    @State private var account = AccountStore.shared
    @State private var groups = GroupsStore.shared
    @State private var dm = DMStore.shared

    var body: some View {
        if account.user != nil, !OfflineFlag.isOn {
            let unread = GroupID.allCases.reduce(0) { $0 + groups.unread($1) } + dm.threads.reduce(0) { $0 + dm.unread($1) }
            Button { router.push(.community, on: .home, chrome: chrome) } label: {
                HStack(spacing: Sp.s3) {
                    SonarIcon(.globe, size: 22).foregroundStyle(Theme.accent)
                        .frame(width: Ctl.l, height: Ctl.l).background(Theme.accent.opacity(0.16), in: Circle())
                    VStack(alignment: .leading, spacing: 1) {
                        Text(t("Сообщество")).sonarFont(.body, weight: .semibold).foregroundStyle(Theme.text)
                        Text(t("Друзья, чаты и то, что слушают в Sonar")).sonarFont(.meta).foregroundStyle(Theme.textSecondary).lineLimit(1)
                    }
                    Spacer(minLength: 0)
                    if unread > 0 {
                        Text("\(unread)").sonarFont(.meta, weight: .bold).monospacedDigit()
                            .padding(.horizontal, Sp.s2).frame(minHeight: Sp.s5)
                            .foregroundStyle(Theme.accentInk).background(Theme.accent, in: Capsule())
                    }
                    SonarIcon(.chevronRight, size: 16).foregroundStyle(Theme.textTertiary)
                }
                .padding(Sp.s3)
                .background(Theme.raised, in: RoundedRectangle(cornerRadius: Sp.s4, style: .continuous))
            }
            .buttonStyle(PressableStyle(scale: 0.98))
            .accessibilityLabel(t("Открыть «Сообщество»"))
            .task { await groups.load() }
        }
    }
}
