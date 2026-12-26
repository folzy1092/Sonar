import SwiftUI

/// «Сообщения» (этап 6, как ПК «Сообщество → Сообщения»): треды с друзьями, лента, карточка трека «Играть» в один тап.
struct MessagesScreen: View {
    @Environment(\.dismiss) private var dismiss
    @State private var store = DMStore.shared

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: Sp.s3) {
                PinnedBarSlot(width: nil)
                    .padding(.top, 8)
                if !store.available {
                    Text(t("Друзья живут на сервере: без входа их не увидеть.")).sonarFont(.small).foregroundStyle(Theme.textSecondary)
                } else if !store.loaded {
                    Text(store.listLoad.failed ? t("Нет связи с сервером Sonar") : t("Загружаю…")).sonarFont(.small).foregroundStyle(Theme.textSecondary)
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
        // «‹» и название закреплены поверх прокрутки: из длинного списка выйти, не мотая наверх
        .pinnedTopBar {
            HStack(spacing: 12) {
                CircleButton(icon: .back, label: "Назад") { dismiss() }
                HeaderTitleCapsule(title: t("Сообщения"))
            }
        }
        .statusBarBackdrop(page: true)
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
    @State private var draft = MessageDraft()
    @State private var loadingOlder = false

    var body: some View {
        let feed = DMCore.timeline(store.messages, thread: threadID)
        let thread = store.threads.first { $0.id == threadID }
        VStack(spacing: 0) {
            HStack {
                CircleButton(icon: .back, label: "Назад") { dismiss() }
                Text(thread?.peer.flatMap { store.names[$0] } ?? thread?.peer ?? "").sonarFont(.sub).lineLimit(1)
                Spacer()
                if let peer = thread?.peer, !peer.isEmpty, RoomLive.shared.usable {
                    NavigationLink(destination: SocialPreviewView(invitePeer: peer)) {
                        SonarIcon(.headphone, size: 20).foregroundStyle(Theme.text)
                            .frame(width: 44, height: 44).background(Theme.raised, in: Circle())
                    }
                    .accessibilityLabel(t("Позвать в комнату"))
                }
            }
            .padding(.horizontal, Sp.s4)
            ScrollViewReader { proxy in
                ScrollView {
                    LazyVStack(alignment: .leading, spacing: Sp.s2) {
                        if store.hasOlder(threadID) {
                            Button(t("Загрузить предыдущие сообщения")) {
                                let anchor = feed.first?.id
                                loadingOlder = true
                                Task {
                                    await store.loadThread(threadID, older: true)
                                    if let anchor { proxy.scrollTo(anchor, anchor: .top) }
                                    loadingOlder = false
                                }
                            }
                            .disabled(loadingOlder)
                        }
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
        .onChange(of: AccountStore.shared.sessionStamp) { _, _ in draft = MessageDraft() }
        .task {
            // свой цикл живых событий: экран списка при переходе сюда уходит и свой отменяет, а из профиля списка нет
            store.openThread = threadID
            await store.loadThread(threadID)
            await store.run()
        }
        .onDisappear { if store.openThread == threadID { store.openThread = nil } }
    }

    private var composer: some View {
        VStack(alignment: .leading, spacing: Sp.s2) {
            if let err = store.lastError {
                Text(err).sonarFont(.meta).foregroundStyle(Theme.danger)
            }
            HStack(spacing: Sp.s2) {
                if let track = draft.track ?? engine.current {
                    Button { draft.track = draft.track == nil ? track : nil } label: {
                        SonarIcon(.music, size: 18)
                            .foregroundStyle(draft.track != nil ? Theme.accentInk : Theme.text)
                            .frame(width: Ctl.m, height: Ctl.m)
                            .background(draft.track != nil ? Theme.accent : Theme.raised, in: Circle())
                    }
                    .accessibilityLabel(t("Прикрепить «{title}»", ["title": track.title]))
                }
                TextField(t("Сообщение"), text: $draft.text, axis: .vertical)
                    .lineLimit(1 ... 5)
                    .padding(.horizontal, Sp.s3).padding(.vertical, 10)
                    .background(Theme.raised, in: RoundedRectangle(cornerRadius: 18, style: .continuous))
                Button { submit() } label: {
                    SonarIcon(.arrowUp, size: 18).foregroundStyle(Theme.accentInk)
                        .frame(width: Ctl.m, height: Ctl.m).background(Theme.accent, in: Circle())
                }
                .accessibilityLabel(t("Отправить"))
                .disabled(draft.sending)
            }
            Text(t("Сообщения не защищены сквозным шифрованием: сервер видит текст и хранит его 30 дней."))
                .sonarFont(.meta).foregroundStyle(Theme.textTertiary)
        }
        .padding(.horizontal, Sp.s4)
        .padding(.vertical, Sp.s2)
    }

    private func submit() {
        guard let request = draft.begin() else { return }
        let session = AccountStore.shared.sessionStamp
        store.lastError = nil
        Task {
            guard session == AccountStore.shared.sessionStamp else { return }
            let sent = await store.send(thread: threadID, text: request.text, attachments: request.attachments, replyTo: nil, id: request.id)
            if session == AccountStore.shared.sessionStamp { draft.finish(request, sent: sent) }
        }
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
                ForEach(Array(m.attachments.enumerated()), id: \.offset) { _, a in
                    AttachmentCard(attachment: a, context: t("Из сообщений"),
                                   onDelete: DMCore.canDelete(m, me: store.me) ? { Task { await store.delete(m) } } : nil)
                }
            }
        }
        .frame(maxWidth: .infinity, alignment: mine ? .trailing : .leading)
        .contextMenu {
            if DMCore.canDelete(m, me: store.me) {
                Button(t("Удалить"), role: .destructive) { Task { await store.delete(m) } }
            }
        }
    }
}
