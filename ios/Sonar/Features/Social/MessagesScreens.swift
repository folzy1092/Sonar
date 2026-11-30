import SwiftUI

/// «Сообщения» (этап 6, как ПК «Вместе → Сообщения»): треды с друзьями, лента, карточка трека «Играть» в один тап.
struct MessagesScreen: View {
    @Environment(\.dismiss) private var dismiss
    @State private var store = DMStore.shared

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: Sp.s3) {
                HStack {
                    CircleButton(icon: .back, label: "Назад") { dismiss() }
                    Spacer()
                }
                SectionTitle(t("Сообщения"))
                if !store.available {
                    Text(t("Друзья живут на сервере: без входа их не увидеть.")).sonarFont(.small).foregroundStyle(Theme.textSecondary)
                } else if !store.loaded {
                    Text(t("Загружаю…")).sonarFont(.small).foregroundStyle(Theme.textSecondary)
                } else if store.threads.isEmpty {
                    Text(t("Открой профиль друга и нажми «Написать» — там же можно кинуть трек."))
                        .sonarFont(.small).foregroundStyle(Theme.textSecondary)
                }
                ForEach(store.threads) { th in
                    NavigationLink {
                        ThreadScreen(threadID: th.id).toolbar(.hidden, for: .navigationBar)
                    } label: {
                        row(th)
                    }
                    .buttonStyle(PressableStyle(scale: 0.98))
                }
                Text(t("Сообщения не защищены сквозным шифрованием: сервер видит текст и хранит его 30 дней."))
                    .sonarFont(.meta).foregroundStyle(Theme.textTertiary)
                    .padding(.top, Sp.s4)
            }
            .padding(.horizontal, Sp.s4)
            .padding(.bottom, 120)
        }
        .task { await store.run() }
    }

    private func row(_ th: DMThread) -> some View {
        let last = DMCore.timeline(store.messages, thread: th.id).last
        let unread = store.unread(th)
        let name = th.peer.flatMap { store.names[$0] } ?? th.peer ?? t("Чат комнаты")
        return HStack(spacing: Sp.s3) {
            FriendAvatar(member: FriendMember(username: th.peer ?? "?", displayName: name, avatarURL: nil), size: Ctl.l)
            VStack(alignment: .leading, spacing: 2) {
                Text(name).sonarFont(.body, weight: .semibold).foregroundStyle(Theme.text).lineLimit(1)
                Text(last.map { $0.deleted ? t("Сообщение удалено") : ($0.text.isEmpty ? t("Трек") : $0.text) } ?? "")
                    .sonarFont(.small).foregroundStyle(Theme.textSecondary).lineLimit(1)
            }
            Spacer(minLength: 0)
            if unread > 0 {
                Text("\(unread)").sonarFont(.meta, weight: .bold).monospacedDigit()
                    .padding(.horizontal, 7).frame(minWidth: 22, minHeight: 22)
                    .foregroundStyle(Theme.accentInk).background(Theme.accent, in: Capsule())
            }
        }
        .contentShape(Rectangle())
    }
}

/// Лента одного треда и поле ввода: «Отправить», прикрепить текущий трек, «Играть» у карточки трека.
struct ThreadScreen: View {
    let threadID: String
    @Environment(\.dismiss) private var dismiss
    @Environment(PlaybackEngine.self) private var engine
    @State private var store = DMStore.shared
    @State private var draft = ""
    @State private var attachCurrent = false

    var body: some View {
        let feed = DMCore.timeline(store.messages, thread: threadID)
        let thread = store.threads.first { $0.id == threadID }
        VStack(spacing: 0) {
            HStack {
                CircleButton(icon: .back, label: "Назад") { dismiss() }
                Text(thread?.peer.flatMap { store.names[$0] } ?? thread?.peer ?? "").sonarFont(.sub).lineLimit(1)
                Spacer()
            }
            .padding(.horizontal, Sp.s4)
            ScrollViewReader { proxy in
                ScrollView {
                    LazyVStack(alignment: .leading, spacing: Sp.s2) {
                        ForEach(feed) { m in bubble(m).id(m.id) }
                    }
                    .padding(Sp.s4)
                }
                .onChange(of: feed.last?.id) { _, id in
                    if let id { withAnimation(Motion.quick) { proxy.scrollTo(id, anchor: .bottom) } }
                }
                .onAppear { if let id = feed.last?.id { proxy.scrollTo(id, anchor: .bottom) } }
            }
            composer
        }
        .padding(.bottom, 90)
        .task {
            // свой цикл живых событий: экран списка при переходе сюда уходит и свой отменяет, а из профиля списка нет
            store.openThread = threadID
            await store.loadThread(threadID)
            await store.read(threadID)
            await store.run()
        }
        .onDisappear { if store.openThread == threadID { store.openThread = nil } }
        .onChange(of: feed.count) { _, _ in Task { await store.read(threadID) } }
    }

    private var composer: some View {
        VStack(alignment: .leading, spacing: Sp.s2) {
            if let err = store.lastError {
                Text(err).sonarFont(.meta).foregroundStyle(Theme.danger)
            }
            HStack(spacing: Sp.s2) {
                if let track = engine.current {
                    Button { attachCurrent.toggle() } label: {
                        SonarIcon(.music, size: 18)
                            .foregroundStyle(attachCurrent ? Theme.accentInk : Theme.text)
                            .frame(width: Ctl.m, height: Ctl.m)
                            .background(attachCurrent ? Theme.accent : Theme.raised, in: Circle())
                    }
                    .accessibilityLabel(t("Прикрепить «{title}»", ["title": track.title]))
                }
                TextField(t("Сообщение"), text: $draft, axis: .vertical)
                    .lineLimit(1 ... 5)
                    .padding(.horizontal, Sp.s3).padding(.vertical, 10)
                    .background(Theme.raised, in: RoundedRectangle(cornerRadius: 18, style: .continuous))
                Button { submit() } label: {
                    SonarIcon(.arrowUp, size: 18).foregroundStyle(Theme.accentInk)
                        .frame(width: Ctl.m, height: Ctl.m).background(Theme.accent, in: Circle())
                }
                .accessibilityLabel(t("Отправить"))
            }
            Text(t("Сообщения не защищены сквозным шифрованием: сервер видит текст и хранит его 30 дней."))
                .sonarFont(.meta).foregroundStyle(Theme.textTertiary)
        }
        .padding(.horizontal, Sp.s4)
        .padding(.vertical, Sp.s2)
    }

    private func submit() {
        var atts: [DMAttachment] = []
        if attachCurrent, let tr = engine.current {
            atts.append(.track(ref: tr.ref, title: tr.title, artist: tr.artist, coverURL: tr.coverURL))
        }
        guard case let .success(text) = DMCore.checkDraft(draft, attachments: atts) else { return }
        store.lastError = nil
        draft = ""
        attachCurrent = false
        Task { await store.send(thread: threadID, text: text, attachments: atts, replyTo: nil) }
    }

    private func bubble(_ m: DMMessage) -> some View {
        let mine = m.from == store.me
        return VStack(alignment: mine ? .trailing : .leading, spacing: 4) {
            if m.deleted {
                Text(t("Сообщение удалено")).sonarFont(.small).italic().foregroundStyle(Theme.textTertiary)
            } else {
                if !m.text.isEmpty {
                    Text(m.text).sonarFont(.body).foregroundStyle(mine ? Theme.accentInk : Theme.text)
                        .padding(.horizontal, Sp.s3).padding(.vertical, 8)
                        .background(mine ? Theme.accent : Theme.raised, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
                }
                ForEach(Array(m.attachments.enumerated()), id: \.offset) { _, a in card(a) }
            }
        }
        .frame(maxWidth: .infinity, alignment: mine ? .trailing : .leading)
        .contextMenu {
            if DMCore.canDelete(m, me: store.me) {
                Button(t("Удалить"), role: .destructive) { Task { await store.delete(m) } }
            }
        }
    }

    @ViewBuilder
    private func card(_ a: DMAttachment) -> some View {
        switch a {
        case let .track(ref, title, artist, cover):
            Button {
                let track = Track(ref: ref, title: title, artist: artist, artists: [], album: nil, durationMs: 0,
                                  coverURL: cover, url: nil, explicit: false, available: true)
                engine.play([track], at: 0, context: t("Из сообщений"))
            } label: {
                HStack(spacing: Sp.s3) {
                    CoverImage(url: cover, cornerRadius: 8).frame(width: 44, height: 44)
                    VStack(alignment: .leading, spacing: 1) {
                        Text(title).sonarFont(.small, weight: .semibold).lineLimit(1)
                        Text(artist).sonarFont(.meta).foregroundStyle(Theme.textSecondary).lineLimit(1)
                    }
                    SonarIcon(.play, size: 16)
                }
                .padding(Sp.s2)
                .frame(maxWidth: 260, alignment: .leading)
                .background(Theme.raised, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
            }
            .buttonStyle(PressableStyle(scale: 0.97))
            .foregroundStyle(Theme.text)
            .accessibilityLabel(t("Играть «{title}»", ["title": title]))
        case let .playlist(_, title, count, _):
            Text("\(title) · \(count)").sonarFont(.small).foregroundStyle(Theme.textSecondary)
        case let .room(_, _, title):
            Text(t("Приглашение в комнату: {title}", ["title": title])).sonarFont(.small).foregroundStyle(Theme.textSecondary)
        }
    }
}
