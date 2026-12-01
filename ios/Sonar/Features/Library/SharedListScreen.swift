import SwiftUI

/// «Плейлист по ссылке» (`docs/PACK_2.md` §7, ПК — `pages/SharedListPage.svelte`): снимок `try-sonar.ru/p/<код>` —
/// шапка, «Слушать», «Сохранить к себе» и треки. Открывается из `sonar://playlist/<код>` (кнопка на странице сайта).
/// Сохранённый раз снимок второй раз не плодит копию: тап открывает её, новых треков дописывает в конец.
struct SharedListScreen: View {
    let code: String
    @Environment(PlaybackEngine.self) private var engine
    @Environment(ChromeState.self) private var chrome
    @Environment(Router.self) private var router
    @Environment(\.dismiss) private var dismiss
    @State private var opened: ShareLinkClient.Opened?
    private var store: PlaylistStore { PlaylistStore.shared }

    private var snap: ListShare.Snapshot? {
        if case let .ready(snap) = opened { return snap }
        return nil
    }

    private var tracks: [Track] { snap.map(ListShare.tracks) ?? [] }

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
                        saved: store.playlist(source: ListShare.source(code)) != nil,
                        saveIcon: .plus,
                        savedIcon: .check,
                        saveLabel: t("Сохранить к себе"),
                        onSave: { save(snap) }
                    )
                    if let total = snap.total, total > snap.tracks.count {
                        Text(t("В ссылке первые {shown} из {total} треков.", ["shown": "\(snap.tracks.count)", "total": "\(total)"]))
                            .sonarFont(.small)
                            .foregroundStyle(Theme.textSecondary)
                            .padding(.top, Sp.s4)
                    }
                    let list = tracks
                    LazyVStack(spacing: 0) {
                        ForEach(Array(list.enumerated()), id: \.element.ref) { index, track in
                            TrackRow(track: track, playing: engine.current?.ref == track.ref) {
                                engine.play(list, at: index, context: snap.name, tapped: true)
                            }
                            .cascade(index < 20 ? index : 0)
                        }
                    }
                    .padding(.top, Sp.s4)
                } else {
                    HStack {
                        CircleButton(icon: .back, label: t("Назад")) { dismiss() }
                        Spacer()
                    }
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
        .scrollIndicators(.hidden)
        .pageBackground()
        .onScrollGeometryChange(for: CGFloat.self) { $0.contentOffset.y + $0.contentInsets.top } action: { _, offset in
            chrome.scrolled(to: offset)
        }
        .task(id: code) { opened = await ShareLinkClient.openList(code: code) }
    }

    private func subtitle(_ snap: ListShare.Snapshot) -> String {
        var parts = [snap.kind == "album" ? t("Альбом по ссылке") : t("Плейлист по ссылке")]
        if let artist = snap.artist { parts.append(artist) }
        if let by = snap.by { parts.append(t("поделился @{name}", ["name": by])) }
        return parts.joined(separator: " · ")
    }

    @ViewBuilder
    private func notice(_ state: ShareLinkClient.Opened) -> some View {
        switch state {
        case .offline:
            HintCard(icon: .info, text: "\(t("Нужна сеть")). \(t("Ссылку на плейлист открою, когда выключишь офлайн-режим."))")
        case .missing:
            HintCard(icon: .info, text: "\(t("Такой ссылки нет")). \(t("Проверь адрес — или её автор удалил аккаунт."))")
        case .failed, .ready:
            HintCard(icon: .info, text: "\(t("Не получилось открыть ссылку")). \(t("Сервер Sonar не ответил. Попробуй ещё раз чуть позже."))")
        }
    }

    /// Уже сохранён — дописать новые треки и открыть копию; нет — свой плейлист с источником `sonar:p/<код>`.
    private func save(_ snap: ListShare.Snapshot) {
        let list = tracks
        if let existing = store.playlist(source: ListShare.source(code)) {
            _ = store.add(list, to: existing.id, atStart: false)
            router.push(.sonarPlaylist(id: existing.id), on: chrome.tab, chrome: chrome)
            return
        }
        guard let id = store.create(name: snap.name, tracks: list, sourceRef: ListShare.source(code)) else {
            router.say(t("Не получилось сохранить: {error}", ["error": snap.name]))
            return
        }
        CommunityStore.shared.markSaved(code) // счётчик «сохранили» для популярных плейлистов «Вместе»
        router.say(t("Сохранено к тебе в плейлисты"))
        router.push(.sonarPlaylist(id: id), on: chrome.tab, chrome: chrome)
    }
}
