import SwiftUI

/// «Плейлист по ссылке» (`docs/PACK_2.md` §7, ПК — `pages/SharedListPage.svelte`): снимок `try-sonar.ru/p/<код>` —
/// шапка, «Слушать», ⊕ «В мои плейлисты» и треки. Открывается из `sonar://playlist/<код>` (кнопка на странице сайта).
/// Сохранённый раз снимок второй раз не плодит копию молча: тост «Уже в твоих плейлистах» с «Открыть» и «Ещё копия».
struct SharedListScreen: View {
    /// Код ссылки `/p/<код>` или `@ник/id` — открытый плейлист из профиля друга (FIXES Э5в §1).
    let code: String
    @Environment(PlaybackEngine.self) private var engine
    @Environment(ChromeState.self) private var chrome
    @Environment(Router.self) private var router
    @Environment(\.dismiss) private var dismiss
    @State private var opened: ShareLinkClient.Opened?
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
            .animation(Motion.quick, value: opened)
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
        .task(id: code) {
            if let p = fromProfile {
                opened = await ShareLinkClient.openProfileList(owner: p.owner, id: p.id)
            } else {
                opened = await ShareLinkClient.openList(code: code)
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
