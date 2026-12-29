import SwiftUI

/// «Плейлист по ссылке» (`docs/PACK_2.md` §7, ПК — `pages/SharedListPage.svelte`): снимок `try-sonar.ru/p/<код>` —
/// шапка, «Слушать», ⊕ «В мои плейлисты» и треки. Открывается из `sonar://playlist/<код>` (кнопка на странице сайта).
/// Сохранённый раз снимок второй раз не плодит копию молча: тост «Уже в твоих плейлистах» с «Открыть» и «Ещё копия».
struct SharedListScreen: View {
    /// Код ссылки `/p/<код>` или `@ник/id` — открытый плейлист из профиля друга (FIXES Э5в §1).
    let code: String
    var client: APIClient?
    @Environment(PlaybackEngine.self) private var engine
    @Environment(ChromeState.self) private var chrome
    @Environment(Router.self) private var router
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var phase
    @Environment(OfflineMode.self) private var offline
    @State private var loaded: ShareLinkClient.Opened?
    @State private var loadedFor: Request?
    @State private var revokedCode: String?

    private struct Request: Equatable {
        let code: String
        let stamp: AccountStore.SessionStamp
        let social: UInt64?
        let active: Bool
        let offline: Bool
    }

    private var request: Request {
        Request(code: code, stamp: AccountStore.shared.sessionStamp,
                social: fromProfile != nil ? FriendsStore.shared.revision : nil,
                active: fromProfile != nil || phase == .active, offline: offline.isOn)
    }

    private var opened: ShareLinkClient.Opened? {
        if code == revokedCode { return .missing }
        return loadedFor == request ? loaded : nil
    }

    /// Плейлист друга показан не весь — «В мои плейлисты» сначала спрашивает (как ПК `SharedListPage.save`).
    @State private var confirmPartialSave = false

    private var snap: ListShare.Snapshot? {
        if case let .ready(snap) = opened { return snap }
        return nil
    }

    private var tracks: [Track] { snap.map(ListShare.tracks) ?? [] }

    /// `@ник/id` → (ник, id); ссылка `/p/<код>` — nil.
    private var fromProfile: (owner: String, id: String)? {
        guard code.hasPrefix("@") else { return nil }
        let parts = code.dropFirst().split(separator: "/", maxSplits: 1).map(String.init)
        return parts.count == 2 ? (parts[0], parts[1]) : nil
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 0) {
                if let snap {
                    PageHeader(
                        cover: snap.cover ?? snap.tracks.first(where: { $0.coverURL != nil })?.coverURL,
                        title: snap.name,
                        subtitle: subtitle(snap),
                        tracks: tracks,
                        context: snap.name,
                        // ⊕ всегда активна: второй раз — тост «Уже в твоих плейлистах» с «Ещё копия» (COMMUNITY Э10)
                        saved: false,
                        saveIcon: .addCircle,
                        savedIcon: .addCircle,
                        saveLabel: t("В мои плейлисты"),
                        onSave: {
                            if fromProfile != nil, cutTotal(snap) != nil { confirmPartialSave = true } else { save(snap) }
                        }
                    )
                    if let total = cutTotal(snap) {
                        let cut = cutText(snap, total: total)
                        Text(fromProfile != nil ? t("Показаны первые {shown} из {total} треков", cut) : t("В ссылке первые {shown} из {total} треков.", cut))
                            .sonarFont(.small)
                            .foregroundStyle(Theme.textSecondary)
                            .padding(.top, Sp.s4)
                    }
                    let list = tracks
                    LazyVStack(spacing: 0) {
                        ForEach(Array(list.enumerated()), id: \.offset) { index, track in
                            TrackRow(track: track, playing: engine.current?.ref == track.ref) {
                                engine.play(list, at: index, context: snap.name, tapped: true)
                            }
                            .coverPrefetch(list, from: index)
                            .modifier(LibraryRowAnchor(id: index))
                        }
                    }
                    .scrollTargetLayout()
                    .padding(.top, Sp.s4)
                } else {
                    PinnedBarSlot(width: nil)
                        .padding(.top, 8)
                    if let opened {
                        notice(opened).padding(.top, 30).transition(.opacity)
                    } else {
                        ProgressView().tint(Theme.textSecondary).frame(maxWidth: .infinity).padding(.top, 40)
                    }
                }
            }
            .padding(.horizontal, Theme.gutter)
            .padding(.bottom, BottomChrome.nestedListInset)
            .animation(fromProfile != nil ? Motion.quick : nil, value: opened)
        }
        .modifier(LibraryList<Int>())
        .scrollIndicators(.hidden)
        // «‹» и название закреплены поверх прокрутки: из длинного списка выйти, не мотая наверх
        .pinnedTopBar {
            HStack(spacing: 12) {
                CircleButton(icon: .back, label: "Назад") { dismiss() }
                Spacer()
            }
        }
        .pageBackground()
        .statusBarBackdrop(page: true)
        .confirmationDialog(t("Сохранить плейлист не целиком?"), isPresented: $confirmPartialSave, titleVisibility: .visible) {
            Button(t("Сохранить")) { if let snap { save(snap) } }
            Button(t("Отмена"), role: .cancel) {}
        } message: {
            if let snap, let total = cutTotal(snap) {
                Text(t("Сохранятся только первые {shown} из {total} треков", cutText(snap, total: total)))
            }
        }
        .onScrollGeometryChange(for: CGFloat.self) { $0.contentOffset.y + $0.contentInsets.top } action: { _, offset in
            chrome.scrolled(to: offset)
        }
        .onReceive(NotificationCenter.default.publisher(for: ShareLinkClient.revoked)) { event in
            if let value = event.object as? String, code == value { hideRevoked() }
        }
        .onDisappear {
            loadedFor = nil
            loaded = nil
            confirmPartialSave = false
        }
        .task(id: request) { await refresh(request) }
    }

    private func hideRevoked() {
        revokedCode = code
        loaded = .missing
        confirmPartialSave = false
    }

    private func refresh(_ key: Request) async {
        loaded = nil
        confirmPartialSave = false
        guard key.active, key.code != revokedCode else { return }
        let result: ShareLinkClient.Opened
        if key.offline {
            result = .offline
        } else if let p = fromProfile {
            result = await ShareLinkClient.openProfileList(owner: p.owner, id: p.id)
        } else if let client {
            result = await ShareLinkClient.readList(code: key.code, client: client)
        } else {
            result = await ShareLinkClient.openList(code: key.code)
        }
        guard !Task.isCancelled, key == request, key.code != revokedCode else { return }
        loadedFor = key
        loaded = result
        guard fromProfile == nil, case .ready = result else { return }
        while !Task.isCancelled {
            do { try await Task.sleep(for: .seconds(60)) } catch { return }
            guard key == request, key.code != revokedCode, !OfflineFlag.isOn,
                  let api = client ?? AccountStore.shared.apiBaseURL.map({ APIClient(base: $0, token: AccountStore.shared.sessionToken) }) else { return }
            if await ShareLinkClient.unavailable(code: key.code, client: api) {
                guard !Task.isCancelled, key == request else { return }
                hideRevoked()
                return
            }
        }
    }

    /// Сколько треков в оригинале, если показаны не все (`ListShare.snapshot` оставляет `total` только когда он больше).
    private func cutTotal(_ snap: ListShare.Snapshot) -> Int? {
        guard let total = snap.total, total > snap.tracks.count else { return nil }
        return total
    }

    private func cutText(_ snap: ListShare.Snapshot, total: Int) -> [String: String] {
        ["shown": "\(snap.tracks.count)", "total": "\(total)"]
    }

    private func subtitle(_ snap: ListShare.Snapshot) -> String {
        if fromProfile != nil {
            return [t("Плейлист из профиля"), snap.by.map { "@\($0)" }].compactMap { $0 }.joined(separator: " · ")
        }
        var parts = [snap.kind == "album" ? t("Альбом по ссылке") : t("Плейлист по ссылке")]
        if let artist = snap.artist { parts.append(artist) }
        if let by = snap.by { parts.append(t("поделился @{name}", ["name": by])) }
        return parts.joined(separator: " · ")
    }

    @ViewBuilder
    private func notice(_ state: ShareLinkClient.Opened) -> some View {
        switch state {
        case .empty:
            HintCard(icon: .info, text: t("В плейлисте нет треков"))
        case .offline:
            HintCard(icon: .info, text: "\(t("Нужна сеть")). \(t("Ссылку на плейлист открою, когда выключишь офлайн-режим."))")
        case .missing where fromProfile != nil:
            HintCard(icon: .info, text: t("Плейлист скрыт или удалён"))
        case .missing:
            HintCard(icon: .info, text: "\(t("Такой ссылки нет")). \(t("Проверь адрес. Возможно, её автор удалил аккаунт."))")
        case .failed, .ready:
            HintCard(icon: .info, text: "\(t("Не получилось открыть ссылку")). \(t("Сервер Sonar не ответил. Попробуй ещё раз чуть позже."))")
        }
    }

    /// ⊕ «В мои плейлисты»: копия с источником `sonar:p/<код>`; уже сохраняли — тост с «Открыть» и «Ещё копия».
    private func save(_ snap: ListShare.Snapshot) {
        let source = fromProfile != nil ? "sonar:u/\(code.dropFirst())" : ListShare.source(code)
        let saved = SaveToMine.save(name: snap.name, tracks: tracks, source: source, router: router) { id in
            router.push(.sonarPlaylist(id: id), on: chrome.tab, chrome: chrome)
        }
        // счётчик «сохранили» для популярных «Сообщество» — только у ссылок
        if saved != nil, fromProfile == nil { CommunityStore.shared.markSaved(code) }
    }
}
