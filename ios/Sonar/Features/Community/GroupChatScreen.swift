import SwiftUI

/// Групповой чат «Общий» / «Deep» / «Новости» (COMMUNITY Э6, как ПК `ChatView` с `lockOf`): лента с подписью автора,
/// карточка трека «Играть», своё — удалить долгим нажатием. «Новости» — только чтение, мут — до срока: вместо поля
/// ввода честная строка. Живые сообщения — сокетом ЛС (`DMStore.run`, события `group.*` → `GroupsStore`).
struct GroupChatScreen: View {
    let chat: GroupID
    @Environment(\.dismiss) private var dismiss
    @Environment(PlaybackEngine.self) private var engine
    @State private var store = GroupsStore.shared
    @State private var dm = DMStore.shared
    @State private var draft = ""
    @State private var attachCurrent = false

    private var thread: String { GroupsCore.thread(chat) }

    var body: some View {
        let feed = DMCore.timeline(store.messages, thread: thread)
        VStack(spacing: 0) {
            HStack(spacing: Sp.s2) {
                CircleButton(icon: .back, label: "Назад") { dismiss() }
                SonarIcon(.globe, size: 18).foregroundStyle(Theme.accent)
                Text(t(chat.title)).sonarFont(.sub).lineLimit(1)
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
            if !store.available(chat) {
                // чат пропал из списка (кончился Deep) — поле ввода не оставляем: каждая отправка была бы 403
                note(t("Этот чат сейчас недоступен."))
            } else if let lock = store.lock(chat) {
                lockLine(lock)
            } else {
                composer
            }
        }
        .padding(.bottom, BottomChrome.nestedListInset)
        .onDisappear { if store.openChat == chat { store.openChat = nil } }
        .task {
            store.openChat = chat
            store.lastError = nil // ошибка прошлого чата сюда не переезжает
            await store.loadChat(chat)
            await store.read(chat)
            await dm.run() // сокет живых событий, пока чат открыт
        }
        .onChange(of: feed.count) { _, _ in Task { await store.read(chat) } }
        .task(id: store.state?.mutedUntil) {
            // мут кончился — список заново, поле ввода вернётся само
            guard let until = store.state?.mutedUntil else { return }
            let left = Double(until) / 1000 - Date().timeIntervalSince1970
            guard left > 0, left < 7 * 86_400 else { return }
            try? await Task.sleep(nanoseconds: UInt64((left + 1) * 1_000_000_000))
            if !Task.isCancelled { await store.load() }
        }
    }

    private func lockLine(_ lock: GroupLock) -> some View {
        let text: String = switch lock {
        case .readOnly: t("Здесь пишут только Sonar и модераторы — читай и слушай.")
        case let .muted(until?):
            t("Ты в муте в чатах до {date}", ["date": Date(timeIntervalSince1970: Double(until) / 1000)
                    .formatted(.dateTime.day().month(.wide).year().hour().minute().locale(currentLang().locale))])
        case .muted(nil): t("Ты в муте в чатах")
        }
        return note(text)
    }

    private func note(_ text: String) -> some View {
        HStack(spacing: Sp.s2) {
            SonarIcon(.lock, size: 14)
            Text(text).sonarFont(.small)
        }
        .foregroundStyle(Theme.textSecondary)
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(Sp.s3)
        .background(Theme.raised, in: RoundedRectangle(cornerRadius: Sp.s4, style: .continuous))
        .padding(.horizontal, Sp.s4)
        .padding(.vertical, Sp.s2)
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
                    .padding(.horizontal, Sp.s3).padding(.vertical, Sp.s2)
                    .background(Theme.raised, in: RoundedRectangle(cornerRadius: Sp.s4, style: .continuous))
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
        let kept = draft
        draft = ""
        attachCurrent = false
        Task {
            // не ушло (слишком часто, ссылка, мут) — вернуть набранное, если человек не начал новое
            let sent = await store.send(chat, text: text, attachments: atts)
            if !sent, draft.isEmpty { draft = kept }
        }
    }

    private func bubble(_ m: DMMessage) -> some View {
        let mine = m.from == store.me
        return VStack(alignment: mine ? .trailing : .leading, spacing: Sp.s1) {
            if !mine {
                Text(store.name(m.from)).sonarFont(.meta, weight: .semibold).foregroundStyle(Theme.textSecondary)
            }
            if m.deleted {
                Text(t("Сообщение удалено")).sonarFont(.small).italic().foregroundStyle(Theme.textTertiary)
            } else {
                if !m.text.isEmpty {
                    Text(m.text).sonarFont(.body).foregroundStyle(mine ? Theme.accentInk : Theme.text)
                        .padding(.horizontal, Sp.s3).padding(.vertical, Sp.s2)
                        .background(mine ? Theme.accent : Theme.raised, in: RoundedRectangle(cornerRadius: Sp.s4, style: .continuous))
                }
                ForEach(Array(m.attachments.enumerated()), id: \.offset) { _, a in
                    switch a {
                    case let .track(ref, title, artist, cover):
                        Button {
                            let track = Track(ref: ref, title: title, artist: artist, artists: [], album: nil, durationMs: 0,
                                              coverURL: cover, url: nil, explicit: false, available: true)
                            engine.play([track], at: 0, context: t(chat.title))
                        } label: {
                            HStack(spacing: Sp.s3) {
                                CoverImage(url: cover, cornerRadius: Sp.s2).frame(width: Ctl.l - Sp.s1, height: Ctl.l - Sp.s1)
                                VStack(alignment: .leading, spacing: 1) {
                                    Text(title).sonarFont(.small, weight: .semibold).lineLimit(1)
                                    Text(artist).sonarFont(.meta).foregroundStyle(Theme.textSecondary).lineLimit(1)
                                }
                                SonarIcon(.play, size: 16)
                            }
                            .padding(Sp.s2)
                            .background(Theme.raised, in: RoundedRectangle(cornerRadius: Sp.s3, style: .continuous))
                        }
                        .buttonStyle(PressableStyle(scale: 0.97))
                        .foregroundStyle(Theme.text)
                        .accessibilityLabel(t("Играть «{title}»", ["title": title]))
                    default:
                        EmptyView()
                    }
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
