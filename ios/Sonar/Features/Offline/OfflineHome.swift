import SwiftUI

/// Главная в офлайне (`docs/OFFLINE.md` §8.2, как ПК `OfflineHome.svelte`): без подборок и релизов — только то,
/// что играет без сети: «Недавно играло», «Любимые офлайн», «Скачанное», «Альбомы» и «Исполнители» (`OfflineGroups`),
/// «Перемешать всё» и «Sonar Mix офлайн» (`OfflineMix`, когда доступного хватает на микс).
@MainActor
struct OfflineHome: View {
    @Environment(PlaybackEngine.self) private var engine
    @Environment(OfflineMode.self) private var offline
    @Environment(LibraryStore.self) private var library
    @Environment(ChromeState.self) private var chrome
    @Environment(Router.self) private var router

    /// Сколько строк в полке — остальное по «›».
    private static let shelfRows = 5
    /// Сколько альбомов в ряду на Главной.
    private static let albumTiles = 12

    @State private var openGroup: OfflineGroup?

    private struct Shelf: Identifiable {
        let id: String
        let title: String
        let tracks: [Track]
        let route: Route
    }

    private var shelves: [Shelf] {
        let filter = offline.filter
        return [
            Shelf(id: "recent", title: t("Недавно играло"), tracks: filter.tracks(PlayHistory.shared.recent), route: .recent),
            Shelf(id: "liked", title: t("Любимые офлайн"), tracks: filter.tracks(library.liked), route: .liked),
            Shelf(id: "saved", title: t("Скачанное"), tracks: DownloadStore.shared.downloaded, route: .downloaded),
        ].filter { !$0.tracks.isEmpty }
    }

    var body: some View {
        let all = offline.availableTracks
        VStack(alignment: .leading, spacing: 0) {
            head(count: all.count)
            actions(all)
                .padding(.top, 16)
            albumsRow(all)
            artistsRow(all)
            if shelves.isEmpty {
                HintCard(icon: .cloudOff, text: t("Пока ничего нет: послушай треки, пока есть сеть, — они останутся в кэше."))
                    .padding(.top, 30)
            }
            ForEach(Array(shelves.enumerated()), id: \.element.id) { index, shelf in
                section(shelf)
                    .padding(.top, 30)
            }
        }
        // один лист на оба ряда — альбомы и исполнители делят `openGroup`
        .sheet(item: $openGroup) { group in
            OfflineGroupSheet(group: group)
        }
    }

    private func head(count: Int) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            Text(t("Офлайн-режим"))
                .font(VisualBeta.enabled ? .title2.bold() : .system(size: 42, weight: .black).width(.expanded))
                .foregroundStyle(Theme.text)
                .lineLimit(1)
                .minimumScaleFactor(0.7)
            Text("\(t("Играет только то, что есть на этом телефоне")) · \(tracksCount(count))")
                .font(.system(size: 17))
                .foregroundStyle(Theme.textSecondary)
                .contentTransition(.numericText())
        }
    }

    /// «Sonar Mix офлайн»: сигналы из истории телефона, лайки из Любимых, случайность — системная.
    private func playMix(_ all: [Track]) {
        let built = OfflineMixSignals.build(refs: all.map(\.ref), signals: PlayHistory.shared.recommendationSignals, tracks: all,
                                            recent: PlayHistory.shared.recommendationRecent)
        let input = MixInput(liked: Set(library.liked.map(\.ref)), signals: built.signals, recentTags: built.recentTags,
                             now: Date().timeIntervalSince1970 * 1000)
        let mix = OfflineMix.rank(all, input: input) { Double.random(in: 0..<1) }
        guard !mix.isEmpty else { return }
        engine.play(mix, at: 0, context: t("Sonar Mix офлайн"), tapped: true)
    }

    @ViewBuilder
    private func albumsRow(_ all: [Track]) -> some View {
        let albums = Array(OfflineGroups.albums(all).prefix(Self.albumTiles))
        if !albums.isEmpty {
            VStack(alignment: .leading, spacing: 10) {
                Text(t("Альбомы"))
                    .sonarFont(.sub)
                    .foregroundStyle(Theme.text)
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(alignment: .top, spacing: 12) {
                        ForEach(albums) { group in
                            LibraryTile(title: group.title, subtitle: group.subtitle, cover: group.cover) {
                                openGroup = group
                            }
                            .frame(width: 140)
                        }
                    }
                }
            }
            .padding(.top, 30)
        }
    }

    /// «Исполнители» — после «Альбомов»: круглые плитки, тап открывает группу так же, как у альбома.
    @ViewBuilder
    private func artistsRow(_ all: [Track]) -> some View {
        let artists = Array(OfflineGroups.artists(all).prefix(Self.albumTiles))
        if !artists.isEmpty {
            VStack(alignment: .leading, spacing: 10) {
                Text(t("Исполнители"))
                    .sonarFont(.sub)
                    .foregroundStyle(Theme.text)
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(alignment: .top, spacing: 12) {
                        ForEach(artists) { group in
                            LibraryTile(title: group.title, subtitle: tracksCount(group.tracks.count), cover: group.cover,
                                        round: true) {
                                openGroup = group
                            }
                            .frame(width: 140)
                        }
                    }
                }
            }
            .padding(.top, 30)
        }
    }

    private func actions(_ all: [Track]) -> some View {
        let hasMix = all.count >= OfflineMix.minPool
        return Group {
            if VisualBeta.enabled {
                VStack(alignment: .leading, spacing: Sp.s2) {
                    actionButtons(all, hasMix: hasMix)
                }
            } else {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 10) { actionButtons(all, hasMix: hasMix) }
                }
            }
        }
    }

    @ViewBuilder
    private func actionButtons(_ all: [Track], hasMix: Bool) -> some View {
        if hasMix {
            Button { playMix(all) } label: {
                Label {
                    Text(t("Sonar Mix офлайн"))
                } icon: {
                    SonarIcon(.wave, size: 18)
                }
                .font(.system(size: 15, weight: .bold))
                .foregroundStyle(Theme.accentInk)
                .padding(.horizontal, 18)
                .frame(height: 44)
                .background(Theme.accent, in: Capsule())
            }
            .buttonStyle(PressableStyle())
        }
        if !VisualBeta.enabled || !all.isEmpty {
            Button {
                engine.play(all.shuffled(), at: 0, context: t("Всё доступное"), tapped: true)
            } label: {
                Label {
                    Text(t("Перемешать всё"))
                } icon: {
                    SonarIcon(.shuffle, size: 18)
                }
                .font(.system(size: 15, weight: .bold))
                .foregroundStyle(hasMix ? Theme.text : Theme.accentInk)
                .padding(.horizontal, 18)
                .frame(height: 44)
                .background(hasMix ? Theme.raised : Theme.accent, in: Capsule())
            }
            .buttonStyle(PressableStyle())
            .disabled(all.isEmpty)
            .opacity(all.isEmpty ? 0.5 : 1)
        }
        Button { offline.set(false) } label: {
            Text(t("Выключить офлайн-режим"))
                .font(.system(size: 15, weight: .semibold))
                .foregroundStyle(VisualBeta.enabled ? VisualBeta.accent : Theme.text)
                .lineLimit(1)
                .minimumScaleFactor(0.8)
                .padding(.horizontal, 18)
                .frame(height: 44)
                .background(VisualBeta.enabled ? VisualBeta.accent.opacity(0.12) : Theme.raised, in: Capsule())
        }
        .buttonStyle(PressableStyle())
    }

    private func section(_ shelf: Shelf) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            Button {
                router.push(shelf.route, on: .home, chrome: chrome)
            } label: {
                HStack(spacing: 8) {
                    Text(shelf.title)
                        .sonarFont(.sub)
                    SonarIcon(.chevronRight, size: 20)
                        .foregroundStyle(Theme.textSecondary)
                }
                .foregroundStyle(Theme.text)
            }
            .buttonStyle(PressableStyle())
            VStack(spacing: 4) {
                ForEach(Array(shelf.tracks.prefix(Self.shelfRows).enumerated()), id: \.element.ref) { index, track in
                    TrackRow(track: track, playing: engine.current?.ref == track.ref) {
                        engine.play(shelf.tracks, at: index, context: shelf.title, tapped: true)
                    }
                }
            }
        }
    }
}
