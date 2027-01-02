import SwiftUI
import UIKit

// Android-порт: android/app/src/main/java/com/folzy/sonar/features/library/ (ArtistScreen, AlbumScreen, PageHeader, PageText) — менять в обоих местах.
/// Шапка страниц артиста и альбома: ‹ и «⋯» сверху («В очередь» у альбома, картинка шапки в «Фото»), крупная обложка,
/// заголовок, подпись и один ряд: «▶ Слушать / ⏸ Пауза», ⤮, «В медиатеку» (папка; у исполнителя — капсула
/// «＋ Подписаться» / «✓ Вы подписаны», PACK_1 §1) и «Поделиться» — всё по 48 (просьба владельца 2026-11-30).
/// Исполнитель (IOS_COMPACT Э6) — аватар **квадратный** 200, как у сервиса, имя `display`.
struct PageHeader: View {
    let cover: String?
    /// Шапка исполнителя (аватар, подписка в ряду кнопок).
    var avatar = false
    let title: String
    let subtitle: String
    let tracks: [Track]
    let context: String
    /// Кнопка «сохранить»: nil — нет (страница ещё грузится).
    var saved: Bool?
    var saveIcon: IconName = .library
    var savedIcon: IconName = .library
    var saveLabel = ""
    var onSave: (@MainActor () -> Void)?
    var shareURL: URL?
    /// «Поделиться» ссылкой `/p/<код>` (`playlist` · `album`, PACK_2 §7); nil — прежний `ShareLink(shareURL)`.
    var listKind: String?
    var listArtist: String?
    var albumRef: String?
    @Environment(PlaybackEngine.self) private var engine

    /// «Слушать» ⇄ «Пауза»: играет эта подборка — пауза, на паузе — продолжить с места.
    private var listen: ListenAction {
        if let albumRef, engine.homeAlbumRef != albumRef { return .start }
        return .resolve(page: context, context: engine.contextTitle, isWave: engine.isWave, hasCurrent: engine.current != nil, isPlaying: engine.isPlaying, ended: engine.queueEnded)
    }

    private var coverSide: CGFloat {
        avatar ? (VisualBeta.enabled ? 148 : 200) : VisualBeta.artworkSide
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            // «‹» и «⋯» рисует `PageTopBar`, закреплённый на ScrollView экрана (`pinnedTopBar`); здесь — место под них.
            // «В медиатеку» и «Поделиться» — в ряду со «Слушать» (просьба владельца 2026-11-30)
            PinnedBarSlot()
                .padding(.top, 8)
            if VisualBeta.enabled {
                VisualListHeading(title: title, detail: subtitle) {
                    CoverImage(url: cover, cornerRadius: avatar ? VisualBeta.listArt / 2 : 14)
                } tools: {
                    pageTools
                }
                if !tracks.isEmpty {
                    VisualPlayActions(pausedOnTap: listen.showsPause, listen: togglePlay, shuffle: startShuffled)
                }
            } else {
                CoverImage(url: cover, cornerRadius: VisualBeta.enabled ? (avatar ? coverSide / 2 : 14) : (avatar ? 12 : 24))
                    .frame(width: coverSide, height: coverSide)
                    .shadow(color: Theme.glow.opacity(0.35), radius: 24, y: 10)
                    .frame(maxWidth: .infinity)
                    .padding(.top, VisualBeta.enabled ? Sp.s3 : Sp.s5)
                Text(title)
                    .sonarFont(.display)
                    .foregroundStyle(Theme.text)
                    .lineLimit(2)
                    .minimumScaleFactor(0.7)
                    .textSelection(.enabled)
                    .padding(.top, VisualBeta.enabled ? Sp.s3 : Sp.s5)
                if !subtitle.isEmpty {
                    Text(subtitle)
                        .sonarFont(.small)
                        .foregroundStyle(Theme.textSecondary)
                        .lineLimit(1)
                        .padding(.top, Sp.s1)
                }
                HStack(spacing: Sp.s3) {
                    ListenCapsuleButton(playing: listen.showsPause, height: Ctl.l) { togglePlay() }
                        .disabled(tracks.isEmpty)
                    CircleButton(icon: .shuffle, size: Ctl.l, label: t("Перемешать"), action: startShuffled)
                        .disabled(tracks.isEmpty)
                    pageTools
                }
                .padding(.top, Sp.s5)
                .animation(Motion.spring, value: saved)
            }
        }
    }

    private func togglePlay() {
        switch listen {
        case .pause: engine.userPause()
        case .resume: engine.userResume()
        case .start:
            guard !tracks.isEmpty else { return }
            if engine.shuffle { engine.toggleShuffle() }
            engine.play(tracks, at: 0, context: context, album: .album(albumRef, count: tracks.count))
        }
    }

    private func startShuffled() {
        guard !tracks.isEmpty else { return }
        if !engine.shuffle { engine.toggleShuffle() }
        engine.play(tracks, at: Int.random(in: 0 ..< tracks.count), context: context,
                    album: .album(albumRef, count: tracks.count))
    }

    private var toolSide: CGFloat { VisualBeta.enabled ? 44 : Ctl.l }

    @ViewBuilder private var pageTools: some View {
        if let saved, let onSave {
            if avatar {
                FollowCapsule(followed: saved) {
                    withAnimation(Motion.spring) { onSave() }
                    Haptics.select()
                }
                .transition(.scale.combined(with: .opacity))
            } else {
                CircleButton(icon: saved ? savedIcon : saveIcon, size: toolSide, filled: saved, label: saveLabel) {
                    withAnimation(Motion.spring) { onSave() }
                    Haptics.select()
                }
                .transition(.scale.combined(with: .opacity))
            }
        }
        // у исполнителя ряд и так полон (капсула подписки) — «Поделиться» в «⋯» сверху
        if !avatar, let listKind, !tracks.isEmpty {
            ListShareButton(kind: listKind, name: title, tracks: tracks, artist: listArtist, cover: cover,
                            fallback: shareURL?.absoluteString, size: toolSide)
        } else if !avatar, let shareURL {
            ShareLink(item: shareURL) {
                SonarIcon(.share, size: 22)
                    .foregroundStyle(Theme.text)
                    .frame(width: toolSide, height: toolSide)
                    .background(Theme.raised.opacity(0.92), in: Circle())
            }
            .buttonStyle(PressableStyle(scale: 0.92))
            .accessibilityLabel(t("Поделиться"))
        }
    }
}

/// «‹» и «⋯» страниц артиста и альбома — закреплены поверх прокрутки (`pinnedTopBar`), чтобы из длинного списка
/// выйти, не мотая наверх. «⋯»: «В очередь» (альбом), «Поделиться» (исполнитель) и картинка шапки в «Фото».
/// Аргументы — те же, что у `PageHeader` (cover, avatar, tracks, shareURL).
private struct PageTopBar: View {
    let cover: String?
    var avatar = false
    let tracks: [Track]
    var shareURL: URL?
    @Environment(PlaybackEngine.self) private var engine
    @Environment(OfflineMode.self) private var offline
    @Environment(Router.self) private var router
    @Environment(\.dismiss) private var dismiss

    private var canSaveCover: Bool { !offline.isOn && CoverSaveAction.available(cover) }
    private var hasMenu: Bool { canSaveCover || (!avatar && !tracks.isEmpty) || (avatar && shareURL != nil) }

    var body: some View {
        HStack(spacing: 12) {
            CircleButton(icon: .back, label: "Назад") { dismiss() }
            Spacer()
            if hasMenu {
                Menu {
                    if !avatar, !tracks.isEmpty {
                        Button {
                            for track in tracks { engine.enqueue(track, next: false) }
                            router.say(t("Треки добавлены в очередь"))
                        } label: {
                            Label(t("В очередь"), systemImage: "text.line.last.and.arrowtriangle.forward")
                        }
                    }
                    if avatar, let shareURL {
                        ShareLink(item: shareURL) {
                            Label(t("Поделиться"), systemImage: "square.and.arrow.up")
                        }
                    }
                    // картинка шапки в «Фото» — обложка альбома или аватар исполнителя (`docs/COVER_SAVE.md`)
                    if canSaveCover {
                        Button {
                            let url = cover
                            CoverSaveAction.run({ url }) { router.say($0) }
                        } label: {
                            Label(avatar ? t("Скачать аватар") : t("Скачать обложку"), systemImage: "photo")
                        }
                    }
                } label: {
                    SonarIcon(.more, size: 22)
                        .foregroundStyle(Theme.text)
                        .frame(width: 52, height: 52)
                        .background(Theme.raised.opacity(0.92), in: Circle())
                }
                .accessibilityLabel(t("Ещё"))
            }
        }
    }
}

/// «＋ Подписаться» / «✓ Вы подписаны» — капсула по тексту, высота 48 (PACK_1 §1, вместо круга с сердцем).
private struct FollowCapsule: View {
    let followed: Bool
    let action: @MainActor () -> Void

    var body: some View {
        Button(action: action) {
            HStack(spacing: Sp.s2) {
                SonarIcon(followed ? .check : .plus, size: 18)
                // на узком SE и в длинных переводах — ужимается, а не вылезает за капсулу
                Text(followed ? t("Вы подписаны") : t("Подписаться"))
                    .sonarFont(.body, weight: .semibold)
                    .lineLimit(1)
                    .minimumScaleFactor(0.75)
                    .layoutPriority(1)
            }
            .foregroundStyle(Theme.text)
            .padding(.horizontal, Sp.s4)
            .frame(height: Ctl.l)
            .background(Theme.raised.opacity(0.92), in: Capsule())
            .overlay(Capsule().strokeBorder(Theme.line, lineWidth: 1))
            .contentTransition(.opacity)
        }
        .buttonStyle(PressableStyle(scale: 0.96))
    }
}

/// Страница артиста (IOS_COMPACT Э6): шапка с квадратным аватаром и строкой чисел, «Популярное» — 5 строк и «Все треки ·
/// N ›», альбомы и синглы, «Репосты» — 3 строки и «Все», «Похожие» — аватары с подписчиками.
struct ArtistScreen: View {
    let ref: String
    let name: String
    @Environment(PlaybackEngine.self) private var engine
    @Environment(ChromeState.self) private var chrome
    @Environment(Router.self) private var router
    @Environment(LibraryStore.self) private var library
    @Environment(OfflineMode.self) private var offline
    @State private var page: (artist: Artist, tracks: [Track], albums: [Album])?
    @State private var failed: String?
    /// Сервис не ответил — страница собрана из Любимых и истории (PACK_3 §2.5).
    @State private var saved = false
    @State private var savedRelogin = false
    @State private var savedCause: String?
    /// Что исполнитель репостнул (только SoundCloud) — раздел под альбомами.
    @State private var reposts: [Track] = []
    @State private var repostsOpen = false
    /// Все треки — ради числа в «Все треки · N»; грузятся после шапки.
    @State private var allTracks: [ArtistTrack]?
    @State private var serviceSimilar: [Artist] = []
    @State private var walking = false
    private static let repostsLimit = 50
    private static let popularRows = 5
    private static let repostRows = 3
    private var collections: PlaylistStore { PlaylistStore.shared }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 0) {
                PageHeader(
                    cover: page?.artist.avatarURL,
                    avatar: true,
                    title: page?.artist.name ?? name,
                    subtitle: stats,
                    tracks: page?.tracks ?? [],
                    context: page?.artist.name ?? name,
                    saved: page.map { collections.isFollowed(artist: $0.artist.ref) },
                    onSave: {
                        guard let artist = page?.artist else { return }
                        let now = collections.toggleFollow(artist)
                        router.say(now ? t("Вы подписаны") : t("Подписка отменена"))
                    },
                    shareURL: page?.artist.url.flatMap(URL.init(string:))
                )
                if saved { savedNote }
                if let page {
                    if !page.tracks.isEmpty {
                        SectionTitle(t("Популярное"))
                        LazyVStack(spacing: 0) {
                            ForEach(Array(page.tracks.prefix(Self.popularRows).enumerated()), id: \.element.ref) { index, track in
                                TrackRow(track: track, playing: engine.current?.ref == track.ref) {
                                    engine.play(page.tracks, at: index, context: page.artist.name, tapped: true)
                                }
                            }
                        }
                        if MusicCore.hasAllTracks(page.artist.ref) { allTracksLink(page.artist) }
                    }
                    let releases = ArtistAlbums.group(page.albums)
                    if releases.singles.isEmpty {
                        // без синглов — одна полка; дубли с известным видом релиза уже склеены, без kind ничего не меняется
                        if !releases.albums.isEmpty { releaseShelf(t("Альбомы и синглы"), releases.albums) }
                    } else {
                        if !releases.albums.isEmpty { releaseShelf(t("Альбомы"), releases.albums) }
                        releaseShelf(t("Синглы и EP"), releases.singles)
                    }
                    if !reposts.isEmpty {
                        repostsSection(artist: page.artist)
                    }
                    let similar = similarArtists(page.artist)
                    if !similar.isEmpty {
                        similarSection(similar)
                        if !offline.isOn { walkLink(page.artist, neighbors: similar) }
                    }
                } else if let failed {
                    HintCard(icon: .info, text: failed).padding(.top, 30)
                } else {
                    ProgressView().tint(Theme.textSecondary).frame(maxWidth: .infinity).padding(.top, 40)
                }
            }
            .padding(.horizontal, Theme.gutter)
            .padding(.bottom, BottomChrome.nestedListInset)
        }
        .scrollIndicators(.hidden)
        .onScrollGeometryChange(for: CGFloat.self) { $0.contentOffset.y + $0.contentInsets.top } action: { _, offset in
            chrome.scrolled(to: offset)
        }
        .pinnedTopBar {
            PageTopBar(cover: page?.artist.avatarURL, avatar: true, tracks: page?.tracks ?? [],
                       shareURL: page?.artist.url.flatMap(URL.init(string:)))
        }
        .pageBackground()
        .statusBarBackdrop(page: true)
        .animation(Motion.spring, value: page?.tracks.count)
        .animation(Motion.spring, value: reposts.count)
        .animation(Motion.spring, value: repostsOpen)
        .task(id: ref) {
            do {
                page = try await MusicCore.shared.artist(ref)
                failed = nil
                saved = false
            } catch {
                await showSaved(or: error)
            }
        }
        .task(id: ref) {
            // репосты — дополнение: не открылись — раздела просто нет
            reposts = (try? await MusicCore.shared.artistReposts(ref, limit: Self.repostsLimit)) ?? []
        }
        .task(id: ref) {
            guard MusicCore.hasAllTracks(ref) else { return }
            allTracks = try? await MusicCore.shared.artistTracks(ref)
        }
        .task(id: ref) {
            serviceSimilar = await MusicCore.shared.similarArtists(ref)
        }
        .pullRefresh(enabled: !offline.isOn) { await refresh() }
    }

    /// «Потянуть вниз» (COMMUNITY Э9): всё заново мимо кэшей (память, `URLCache`); старое видно, пока не пришло
    /// новое. Сеть не ответила — тихий тост, страница остаётся. Потом — новинки исполнителей заново.
    private func refresh() async {
        do {
            let fresh = try await HTTP.$fresh.withValue(true) { try await MusicCore.shared.artist(ref) }
            withAnimation(Motion.spring) {
                page = fresh
                failed = nil
                saved = false
            }
        } catch {
            router.say(t("Не удалось обновить"))
            return
        }
        // дополнения — разом, параллельно; не открылось — остаётся прежнее
        let artistRef = ref, limit = Self.repostsLimit, wantAll = MusicCore.hasAllTracks(ref)
        let (reps, all, similar) = await HTTP.$fresh.withValue(true) { () async -> ([Track]?, [ArtistTrack]?, [Artist]) in
            async let reps = MusicCore.shared.artistReposts(artistRef, limit: limit)
            async let all = Self.freshAllTracks(artistRef, wanted: wantAll)
            async let similar = MusicCore.shared.similarArtists(artistRef)
            return (try? await reps, await all, await similar)
        }
        if let reps { reposts = reps }
        if let all { allTracks = all }
        if !similar.isEmpty { serviceSimilar = similar }
        Task { await ReleaseNotifier.shared.checkAfterPage() }
    }

    /// «Все треки» мимо кэша — только у сервисов, где они есть; не вышло — nil.
    private static func freshAllTracks(_ ref: String, wanted: Bool) async -> [ArtistTrack]? {
        guard wanted else { return nil }
        return try? await MusicCore.shared.artistTracks(ref, fresh: true)
    }

    /// Сервис не отвечает: что есть в Любимых и истории — вместо ошибки.
    private func showSaved(or error: Error) async {
        let relogin = Service(ref: ref) == .soundcloud ? await MusicCore.shared.soundCloudNeedsLogin() : false
        guard !Task.isCancelled else { return }
        let reason = ServiceErrorText.text(error, service: Service(ref: ref), subject: .list)
        // в офлайне — прежнее поведение: сеть закрыта нарочно, «не отвечает» было бы враньём (как ПК)
        let local = OfflineFlag.isOn ? nil : SavedArtistPage.build(
            artistRef: ref, liked: library.liked, recent: PlayHistory.shared.recommendationRecent,
            plays: SavedArtistPage.playCounts(PlayHistory.shared.recommendationSignals),
            followed: collections.artists.first { $0.artist.ref == ref }?.artist
        )
        guard let local else {
            failed = reason
            return
        }
        savedRelogin = relogin
        savedCause = reason
        page = (local.artist, local.tracks, [])
        saved = true
        failed = nil
    }

    /// Кэш страницы не означает, что аккаунт слетел. Кнопка входа только для подтверждённого отказа.
    private var savedNote: some View {
        HStack(spacing: Sp.s3) {
            Text([savedCause, t("Показываю сохранённые треки")].compactMap { $0 }.joined(separator: " · "))
                .sonarFont(.meta)
                .foregroundStyle(Theme.textSecondary)
            if savedRelogin {
                Button { SoundCloudRelogin.shared.signInNow() } label: {
                    Text(t("Войти заново")).sonarFont(.meta, weight: .semibold).foregroundStyle(Theme.text)
                }
                .buttonStyle(PressableStyle(scale: 0.95, haptic: false))
            }
        }
        .padding(.top, Sp.s4)
        .transition(.opacity)
    }

    /// «Все треки · N ›» — свой экран со всеми треками и сортировкой.
    private func allTracksLink(_ artist: Artist) -> some View {
        Button {
            router.push(.artistTracks(ref: artist.ref, name: artist.name), on: chrome.tab, chrome: chrome)
        } label: {
            HStack(spacing: Sp.s2) {
                Text(allTracks.map { t("Все треки · {n}", ["n": "\($0.count)"]) } ?? t("Все треки"))
                    .sonarFont(.body, weight: .medium)
                    .contentTransition(.numericText())
                SonarIcon(.chevronRight, size: 14)
                Spacer()
            }
            .foregroundStyle(Theme.textSecondary)
            .frame(height: Ctl.l)
            .contentShape(Rectangle())
        }
        .buttonStyle(PressableStyle(scale: 0.98, haptic: false))
        .animation(Motion.spring, value: allTracks?.count)
    }

    /// «Прогулка по похожим» — Sonar Mix от исполнителя по соседям (`ArtistWalkFeed`, как прогулка по карте на ПК).
    /// Капсула по тексту, как «Подписаться» в шапке, и с отступом от полки «Похожие» (владелец 2026-12-15).
    private func walkLink(_ artist: Artist, neighbors: [Artist]) -> some View {
        Button {
            startWalk(artist, neighbors: neighbors)
        } label: {
            HStack(spacing: Sp.s2) {
                SonarIcon(.wave, size: 18)
                Text(t("Прогулка по похожим"))
                    .sonarFont(.body, weight: .semibold)
                    .lineLimit(1)
                    .minimumScaleFactor(0.75)
                    .layoutPriority(1)
                if walking { ProgressView().controlSize(.small).tint(Theme.textSecondary) }
            }
            .foregroundStyle(Theme.text)
            .padding(.horizontal, Sp.s4)
            .frame(height: Ctl.l)
            .background(Theme.raised.opacity(0.92), in: Capsule())
            .overlay(Capsule().strokeBorder(Theme.line, lineWidth: 1))
            .contentShape(Capsule())
        }
        .buttonStyle(PressableStyle(scale: 0.96, haptic: false))
        .disabled(walking)
        .padding(.top, Sp.s5)
        .animation(Motion.spring, value: walking)
    }

    private func startWalk(_ artist: Artist, neighbors: [Artist]) {
        walking = true
        Task {
            defer { walking = false }
            let feed = ArtistWalkFeed(origin: artist, neighbors: neighbors)
            let first = await feed.first()
            guard !first.isEmpty else {
                router.say(t("Ни у исполнителя, ни у соседей не нашлось треков"))
                return
            }
            engine.playWalk(first, feed: feed)
        }
    }

    /// «Репосты» и рядом значок репоста с ником исполнителя; 3 строки и «Все».
    private func repostsSection(artist: Artist) -> some View {
        let title = t("Репосты {name}", ["name": artist.name])
        let shown = repostsOpen ? reposts : Array(reposts.prefix(Self.repostRows))
        return VStack(alignment: .leading, spacing: 0) {
            HStack(alignment: .firstTextBaseline, spacing: 10) {
                Text(t("Репосты"))
                    .sonarFont(.sub)
                    .foregroundStyle(Theme.text)
                Label {
                    Text(artist.name).lineLimit(1)
                } icon: {
                    SonarIcon(.repeatAll, size: 13)
                }
                .sonarFont(.meta, weight: .semibold)
                .foregroundStyle(Theme.textSecondary)
                .accessibilityLabel(title)
                Spacer(minLength: Sp.s2)
                if reposts.count > Self.repostRows {
                    Button { repostsOpen.toggle() } label: {
                        Text(repostsOpen ? t("Свернуть") : t("Все"))
                            .sonarFont(.small)
                            .foregroundStyle(Theme.textSecondary)
                    }
                    .buttonStyle(PressableStyle(scale: 0.95, haptic: false))
                }
            }
            .padding(.top, Sp.s5)
            .padding(.bottom, Sp.s2)
            LazyVStack(spacing: 0) {
                ForEach(Array(shown.enumerated()), id: \.element.ref) { index, track in
                    TrackRow(track: track, playing: engine.current?.ref == track.ref) {
                        engine.play(reposts, at: index, context: title, tapped: true)
                    }
                    .coverPrefetch(shown, from: index)
                }
            }
        }
        .transition(.opacity.combined(with: .move(edge: .bottom)))
    }

    /// Свои связи (общие треки в Любимых и истории), потом похожие от сервиса.
    private func similarArtists(_ artist: Artist) -> [Artist] {
        let own = SimilarArtists.fromTracks(library.liked + PlayHistory.shared.recommendationRecent, artistRef: artist.ref).map(\.artist)
        return SimilarArtists.merge(own: own, service: serviceSimilar, artistRef: artist.ref)
    }

    /// Полка релизов: заголовок и горизонтальный ряд карточек.
    private func releaseShelf(_ title: String, _ albums: [Album]) -> some View {
        VStack(alignment: .leading, spacing: 0) {
            SectionTitle(title)
            ScrollView(.horizontal) {
                HStack(alignment: .top, spacing: Sp.s4) {
                    ForEach(albums, id: \.ref) { album in
                        ReleaseCard(album: album) {
                            router.push(.album(ref: album.ref, title: album.title), on: chrome.tab, chrome: chrome)
                        }
                    }
                }
                .scrollTargetLayout()
            }
            .scrollIndicators(.hidden)
            .scrollClipDisabled()
            .scrollTargetBehavior(.viewAligned)
        }
    }

    /// «Похожие» — полка квадратных аватаров 132, под каждым ник и число подписчиков.
    private func similarSection(_ list: [Artist]) -> some View {
        VStack(alignment: .leading, spacing: 0) {
            SectionTitle(t("Похожие"))
            ScrollView(.horizontal) {
                HStack(alignment: .top, spacing: Sp.s4) {
                    ForEach(Array(list.enumerated()), id: \.element.ref) { index, other in
                        Button {
                            router.push(.artist(ref: other.ref, name: other.name), on: chrome.tab, chrome: chrome)
                        } label: {
                            VStack(alignment: .leading, spacing: 2) {
                                CoverImage(url: other.avatarURL, cornerRadius: 12)
                                    .frame(width: VisualBeta.enabled ? 116 : 132, height: VisualBeta.enabled ? 116 : 132)
                                Text(other.name)
                                    .sonarFont(.small, weight: .medium)
                                    .foregroundStyle(Theme.text)
                                    .lineLimit(1)
                                    .padding(.top, Sp.s2)
                                if let followers = other.followers, followers > 0 {
                                    Text("\(CompactNumber.format(followers, lang: currentLang())) \(tn(followers, "подписчик", "подписчика", "подписчиков"))")
                                        .sonarFont(.meta)
                                        .foregroundStyle(Theme.textSecondary)
                                        .lineLimit(1)
                                }
                            }
                            .frame(width: VisualBeta.enabled ? 116 : 132, alignment: .leading)
                        }
                        .buttonStyle(PressableStyle(scale: 0.96))
                    }
                }
                .scrollTargetLayout()
            }
            .scrollIndicators(.hidden)
            .scrollClipDisabled()
            .scrollTargetBehavior(.viewAligned)
        }
        .transition(.opacity)
    }

    /// Под именем — одна строка чисел на языке Sonar: «71,6 тыс. слушателей · 109,3 тыс. подписчиков»; чего у сервиса
    /// нет — не показываем; совсем ничего — название сервиса.
    private var stats: String {
        let lang = currentLang()
        var parts: [String] = []
        if let n = page?.artist.listeners, n > 0 {
            parts.append("\(CompactNumber.format(n, lang: lang)) \(tn(n, "слушатель", "слушателя", "слушателей"))")
        }
        if let n = page?.artist.followers, n > 0 {
            parts.append("\(CompactNumber.format(n, lang: lang)) \(tn(n, "подписчик", "подписчика", "подписчиков"))")
        }
        return parts.isEmpty ? t(Service(ref: ref)?.title ?? "") : parts.joined(separator: " · ")
    }
}

/// «Все треки» исполнителя (IOS_COMPACT Э6, порт вкладки «Треки» ПК): до 1000, сортировка популярные · новые · название ·
/// длительность; список — `LazyVStack`, каскад только у первых 20 строк.
struct ArtistTracksScreen: View {
    let ref: String
    let name: String
    @Environment(PlaybackEngine.self) private var engine
    @Environment(\.dismiss) private var dismiss
    @State private var tracks: [ArtistTrack]?
    @State private var failed: String?
    @State private var sort: ArtistTrackSort = .popular
    /// Отсортированный список — пересчитывается по смене сортировки и загрузке, а не в каждом `body`.
    @State private var list: [Track] = []

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 0) {
                // «‹» рисует закреплённая панель (`pinnedTopBar` ниже на ScrollView); здесь — место под неё
                HStack(spacing: Sp.s3) {
                    PinnedBarSlot(width: Ctl.m, height: Ctl.m)
                    Spacer()
                }
                .padding(.top, Sp.s2)
                Text(name)
                    .sonarFont(.display)
                    .foregroundStyle(Theme.text)
                    .lineLimit(2)
                    .padding(.top, Sp.s4)
                Text(tracks.map { t("Все треки · {n}", ["n": "\($0.count)"]) } ?? t("Все треки"))
                    .sonarFont(.small)
                    .foregroundStyle(Theme.textSecondary)
                    .padding(.top, Sp.s1)
                ScrollView(.horizontal) {
                    HStack(spacing: Sp.s2) {
                        ForEach(ArtistTrackSort.allCases, id: \.self) { option in
                            Button { withAnimation(Motion.spring) { sort = option } } label: {
                                Text(t(option.label))
                                    .sonarFont(.small, weight: sort == option ? .semibold : .regular)
                                    .foregroundStyle(sort == option ? Theme.accentInk : Theme.text)
                                    .padding(.horizontal, 14)
                                    .frame(height: Ctl.s)
                                    .background(sort == option ? Theme.accent : Theme.raised, in: Capsule())
                            }
                            .buttonStyle(PressableStyle(scale: 0.95))
                        }
                    }
                }
                .scrollIndicators(.hidden)
                .padding(.top, Sp.s4)
                if let failed {
                    HintCard(icon: .info, text: failed).padding(.top, 30)
                } else if tracks == nil {
                    ProgressView().tint(Theme.textSecondary).frame(maxWidth: .infinity).padding(.top, 40)
                } else {
                    LazyVStack(spacing: 0) {
                        ForEach(Array(list.enumerated()), id: \.element.ref) { index, track in
                            TrackRow(track: track, playing: engine.current?.ref == track.ref) {
                                engine.play(list, at: index, context: name, tapped: true)
                            }
                            .coverPrefetch(list, from: index)
                            .modifier(LibraryRowAnchor(id: track.ref))
                        }
                    }
                    .scrollTargetLayout()
                    .padding(.top, Sp.s3)
                }
            }
            .padding(.horizontal, Theme.gutter)
            .padding(.bottom, BottomChrome.nestedListInset)
        }
        .modifier(LibraryList<String>())
        .scrollIndicators(.hidden)
        .pinnedTopBar {
            HStack(spacing: Sp.s3) {
                CircleButton(icon: .back, size: Ctl.m, label: t("Назад")) { dismiss() }
                Spacer()
            }
        }
        .pageBackground()
        .statusBarBackdrop(page: true)
        .onChange(of: sort) { _, value in list = value.apply(tracks ?? []).map(\.track) }
        .task(id: ref) {
            do {
                let loaded = try await MusicCore.shared.artistTracks(ref)
                tracks = loaded
                list = sort.apply(loaded).map(\.track)
            } catch {
                failed = error.localizedDescription
            }
        }
    }
}

/// Страница альбома или релиза.
struct AlbumScreen: View {
    let ref: String
    let title: String
    @Environment(PlaybackEngine.self) private var engine
    @Environment(ChromeState.self) private var chrome
    @Environment(Router.self) private var router
    @Environment(OfflineMode.self) private var offline
    @State private var page: (album: Album, tracks: [Track])?
    @State private var failed: String?
    private var collections: PlaylistStore { PlaylistStore.shared }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 0) {
                PageHeader(
                    cover: page?.album.coverURL,
                    title: page?.album.title ?? title,
                    subtitle: subtitle,
                    tracks: page?.tracks ?? [],
                    context: page?.album.title ?? title,
                    saved: page.map { collections.isSaved(album: $0.album.ref) },
                    saveLabel: page.map { collections.isSaved(album: $0.album.ref) } == true ? t("Убрать из медиатеки") : t("Сохранить в медиатеку"),
                    onSave: {
                        guard let album = page?.album else { return }
                        let now = collections.toggleSave(album)
                        router.say(now ? t("Альбом в медиатеке") : t("Альбом убран из медиатеки"))
                    },
                    shareURL: page?.album.url.flatMap(URL.init(string:)),
                    listKind: "album",
                    listArtist: page?.album.artist,
                    albumRef: page?.album.ref
                )
                if let page {
                    LazyVStack(spacing: 4) {
                        ForEach(Array(page.tracks.enumerated()), id: \.offset) { index, track in
                            TrackRow(track: track, playing: engine.current?.ref == track.ref) {
                                engine.play(page.tracks, at: index, context: page.album.title, tapped: true,
                                            album: .album(page.album.ref, count: page.tracks.count))
                            }
                            .coverPrefetch(page.tracks, from: index)
                            .modifier(LibraryRowAnchor(id: index))
                        }
                    }
                    .scrollTargetLayout()
                    .padding(.top, 22)
                } else if let failed {
                    HintCard(icon: .info, text: failed).padding(.top, 30)
                } else {
                    ProgressView().tint(Theme.textSecondary).frame(maxWidth: .infinity).padding(.top, 40)
                }
            }
            .padding(.horizontal, Theme.gutter)
            .padding(.bottom, BottomChrome.nestedListInset)
        }
        .modifier(LibraryList<Int>())
        .scrollIndicators(.hidden)
        .onScrollGeometryChange(for: CGFloat.self) { $0.contentOffset.y + $0.contentInsets.top } action: { _, offset in
            chrome.scrolled(to: offset)
        }
        .pinnedTopBar {
            PageTopBar(cover: page?.album.coverURL, tracks: page?.tracks ?? [],
                       shareURL: page?.album.url.flatMap(URL.init(string:)))
        }
        .pageBackground()
        .statusBarBackdrop(page: true)
        .task(id: ref) {
            do {
                page = try await MusicCore.shared.album(ref)
                failed = nil
            } catch {
                failed = ServiceErrorText.text(error, service: Service(ref: ref), subject: .list)
            }
        }
        .pullRefresh(enabled: !offline.isOn) { await refresh() }
    }

    /// «Потянуть вниз» (COMMUNITY Э9): альбом заново мимо кэшей; не вышло — тост, старое остаётся.
    private func refresh() async {
        do {
            let fresh = try await HTTP.$fresh.withValue(true) { try await MusicCore.shared.album(ref) }
            withAnimation(Motion.spring) {
                page = fresh
                failed = nil
            }
        } catch {
            router.say(t("Не удалось обновить"))
        }
    }

    private var subtitle: String {
        guard let album = page?.album else { return "" }
        var parts = [album.artist]
        if let year = album.year { parts.append(String(year)) }
        if let count = page?.tracks.count, count > 0 { parts.append(tracksCount(count)) }
        return parts.joined(separator: " · ")
    }
}
