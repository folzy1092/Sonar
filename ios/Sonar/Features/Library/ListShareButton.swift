import SwiftUI

/// У плейлиста перед публикацией показываем тот же очищенный снимок, что уйдёт на сервер.
/// У альбома остаётся быстрый код. Без сети и без входа — системная отправка текста или ссылки сервиса.
struct ListShareButton: View {
    let kind: String
    let name: String
    let tracks: [Track]
    var artist: String?
    var cover: String?
    var fallback: String?
    /// id своего плейлиста Sonar (не альбом, не Любимые): по нему ссылка остаётся живой — `ListShareLive`.
    var playlistID: String?
    var size: CGFloat = 52
    @Environment(OfflineMode.self) private var offline
    @Environment(Router.self) private var router
    @State private var preview: PlaylistCard?
    @State private var sharing = false
    @State private var shareItem: ListShareItem?
    @State private var gate = ShareAttemptGate()

    private var online: Bool { !offline.isOn && AccountStore.shared.signedIn }

    var body: some View {
        Group {
            if online {
                Button(action: share) {
                    ZStack {
                        SonarIcon(.share, size: 22).opacity(sharing ? 0 : 1)
                        if sharing { ProgressView().tint(Theme.text) }
                    }
                    .foregroundStyle(Theme.text)
                    .frame(width: size, height: size)
                    .background(Theme.raised.opacity(0.92), in: Circle())
                    .animation(Motion.quick, value: sharing)
                }
                .disabled(sharing)
            } else if let fallback {
                ShareLink(item: fallback) {
                    SonarIcon(.share, size: 22)
                        .foregroundStyle(Theme.text)
                        .frame(width: size, height: size)
                        .background(Theme.raised.opacity(0.92), in: Circle())
                }
            }
        }
        .buttonStyle(PressableStyle(scale: 0.92))
        .accessibilityLabel(t("Поделиться"))
        .onDisappear {
            gate.invalidate()
            sharing = false
        }
        .onChange(of: preview == nil ? nil : shareBody) { _, updated in
            if let preview, preview.payload != updated { self.preview = nil }
        }
        .sheet(item: $preview) { card in
            PlaylistCardSheet(card: card)
                .presentationDetents([.medium, .large])
                .presentationBackground(Theme.background)
        }
        .sheet(item: $shareItem) { item in
            ActivitySheet(items: item.items) { _ in }
                .presentationDetents([.medium, .large])
        }
    }

    private var shareBody: JSONValue? {
        ListShare.body(kind: kind, name: name, tracks: tracks, artist: artist, cover: cover, playlistID: playlistID)
    }

    private func share() {
        guard online, !sharing else { return }
        if kind == "playlist", let user = AccountStore.shared.user {
            let source = ListShare.liveSource(playlistID)
            let payload = shareBody
            if payload != nil || source != nil {
                preview = PlaylistCard(payload: payload, source: source, author: user.username,
                                       owner: user.id, stamp: AccountStore.shared.sessionStamp)
                return
            }
        }
        guard kind == "album", let body = shareBody else {
            router.say(t("Нечем делиться: в списке нет треков из сервисов"))
            return
        }
        sharing = true
        let ticket = gate.begin()
        let lang = currentLang().rawValue
        Task {
            let outcome = await ShareLinkClient.shareList(body: body)
            // ушли с экрана или попытка уже закрыта — ничего не показываем (поздний код лишь лёг в кэш)
            guard gate.claim(ticket) else { return }
            sharing = false
            present(outcome, lang: lang)
        }
    }

    /// Короткая ссылка — в лист «Поделиться»; не успели, офлайн или сбой — сразу fallback (текст списка или ссылка
    /// сервиса), а если его нет — тост.
    private func present(_ outcome: ListShareOutcome, lang: String) {
        switch outcome {
        case let .ready(code, _):
            if let url = ListShare.url(code: code, lang: lang) {
                shareItem = ListShareItem(items: [url])
            } else {
                showFallback(t("Не получилось сделать ссылку: {error}", ["error": "bad_code"]))
            }
        // запрос ещё идёт и дойдёт в фоне — «не ответил» тут было бы неправдой
        case .slow: showFallback(t("Готовим ссылку…"))
        case .failed(.offline): showFallback(t("В офлайне ссылку не сделать"))
        case .failed(.signedOut): showFallback(t("Войди в аккаунт Sonar, чтобы делиться плейлистами"))
        case .failed(.timeout): showFallback(t("Сервер Sonar не ответил. Попробуй ещё раз чуть позже."))
        case let .failed(.server(why)): showFallback(t("Не получилось сделать ссылку: {error}", ["error": why]))
        }
    }

    private func showFallback(_ message: String) {
        if let fallback, !fallback.isEmpty {
            shareItem = ListShareItem(items: [fallback])
        } else {
            router.say(message)
        }
    }
}

private struct ListShareItem: Identifiable {
    let id = UUID()
    let items: [Any]
}

private struct PlaylistCard: Identifiable {
    let id = UUID()
    let payload: JSONValue?
    let source: String?
    let author: String
    let owner: String
    let stamp: AccountStore.SessionStamp

    @MainActor var current: Bool {
        stamp == AccountStore.shared.sessionStamp && owner == ShareLinkClient.signedInUserId()
    }

    var key: String {
        ListCodeCache.key(userId: owner, body: payload ?? .object(["source": .string(source ?? "")]))
    }
}

private struct PlaylistCardSheet: View {
    let card: PlaylistCard
    @Environment(\.dismiss) private var dismiss
    @Environment(OfflineMode.self) private var offline
    @State private var activeCode: String?
    @State private var busy = true
    @State private var confirmRevoke = false
    @State private var errorMessage: String?
    @State private var lookupFailed = false
    @State private var revoked = false
    @State private var shareItem: ListShareItem?

    var body: some View {
        VStack(alignment: .leading, spacing: Sp.s4) {
            HStack {
                Text(t("Публичная карточка")).sonarFont(.h2)
                Spacer()
                CircleButton(icon: .close, label: t("Закрыть")) { dismiss() }
            }
            if card.current {
                ScrollView {
                    LazyVStack(alignment: .leading, spacing: Sp.s3) {
                        if let snap = card.payload.flatMap(ListShare.snapshot) {
                            Text(snap.name).sonarFont(.h2)
                            Text("@\(card.author)").foregroundStyle(Theme.textSecondary)
                            Text(t("По ссылке будут видны название, автор и треки."))
                            if card.source != nil { Text(t("Состав будет обновляться вместе с плейлистом.")) }
                            if let total = snap.total {
                                Text(t("В ссылке первые {shown} из {total} треков.",
                                       ["shown": "\(snap.tracks.count)", "total": "\(total)"]))
                            }
                            ForEach(snap.tracks, id: \.ref) { item in
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(item.title).sonarFont(.body, weight: .medium)
                                    Text(item.artist).foregroundStyle(Theme.textSecondary)
                                }
                                .accessibilityElement(children: .combine)
                            }
                        } else {
                            Text(t("Нечем делиться: в списке нет треков из сервисов"))
                        }
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .sonarFont(.small)
                }
                if busy { ProgressView().tint(Theme.text).frame(maxWidth: .infinity) }
                if let errorMessage { Text(errorMessage).sonarFont(.small).foregroundStyle(Theme.danger) }
                if revoked { Text(t("Ссылка отозвана")).sonarFont(.small) }
                Group {
                    if lookupFailed {
                        SecondaryButton(title: t("Повторить")) { Task { await lookup() } }
                    }
                    if card.payload != nil {
                        AccentCapsuleButton(icon: .share, title: t("Поделиться")) { Task { await publish() } }
                    }
                    if activeCode != nil {
                        SecondaryButton(title: t("Отозвать ссылку"), role: .destructive) { confirmRevoke = true }
                    }
                }
                .disabled(busy || offline.isOn)
            }
        }
        .foregroundStyle(Theme.text)
        .padding(Theme.gutter)
        .task { await lookup() }
        .onChange(of: card.current && !offline.isOn, initial: true) { _, valid in if !valid { dismiss() } }
        .alert(t("Отозвать ссылку?"), isPresented: $confirmRevoke) {
            Button(t("Отозвать ссылку"), role: .destructive) { Task { await revoke() } }
            Button(t("Отмена"), role: .cancel) {}
        } message: {
            Text(t("По старой ссылке плейлист больше не откроется."))
        }
        .sheet(item: $shareItem) { item in
            ActivitySheet(items: item.items) { _ in }
                .presentationDetents([.medium, .large])
        }
    }

    private func lookup() async {
        guard card.current, !offline.isOn else { return }
        busy = true
        defer { busy = false }
        lookupFailed = false
        errorMessage = nil
        let cached = ListCodeCache.shared.code(for: card.key)
        guard let source = card.source else {
            activeCode = cached
            return
        }
        do {
            let code = try await ShareLinkClient.lookup(source: source, client: ShareLinkClient.listClient())
            guard !Task.isCancelled, card.current, !offline.isOn else { return }
            if ListCodeCache.shared.code(for: card.key) == cached {
                if let code {
                    ListCodeCache.shared.store(code, for: card.key)
                } else {
                    ListCodeCache.shared.forget(key: card.key, matching: cached, source: source, live: .shared)
                }
            }
            activeCode = ListCodeCache.shared.code(for: card.key)
        } catch {
            guard card.current else { return }
            lookupFailed = true
            errorMessage = t("Сервер Sonar не ответил. Попробуй ещё раз чуть позже.")
        }
    }

    private func publish() async {
        guard !busy, card.current, !offline.isOn, let payload = card.payload else { return }
        busy = true
        defer { busy = false }
        errorMessage = nil
        let outcome = await ShareLinkClient.listCode(body: payload, intent: .publish)
        guard card.current else { return }
        guard case let .success(code) = outcome, let url = ListShare.url(code: code, lang: currentLang().rawValue) else {
            errorMessage = t("Сервер Sonar не ответил. Попробуй ещё раз чуть позже.")
            return
        }
        ListCodeCache.shared.store(code, for: card.key)
        ListShareLive.shared.remember(source: card.source)
        activeCode = code
        lookupFailed = false
        revoked = false
        shareItem = ListShareItem(items: [url])
    }

    private func revoke() async {
        guard !busy, card.current, !offline.isOn, let code = activeCode else { return }
        busy = true
        defer { busy = false }
        errorMessage = nil
        do {
            try await ShareLinkClient.revoke(code: code, client: ShareLinkClient.listClient())
            guard card.current else { return }
            ListCodeCache.shared.forget(key: card.key, matching: code, source: card.source, live: .shared)
            NotificationCenter.default.post(name: ShareLinkClient.revoked, object: code)
            activeCode = ListCodeCache.shared.code(for: card.key)
            revoked = activeCode == nil
        } catch {
            errorMessage = t("Не удалось отозвать ссылку")
        }
    }
}
