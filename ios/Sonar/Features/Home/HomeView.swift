import SwiftUI
import UIKit

/// Главная (`IMG_6764`, `IMG_6765`, `photo_5`): знак Sonar и колокольчик, поле точек Sonar Mix,
/// приветствие по местному времени и большая кнопка, подборки «Для вас» и «Открытия» (мозаика из
/// четырёх обложек), «Недавнее» страницами по четыре трека, «Релизы». Данные — `HomeFeed` и
/// `PlayHistory` (на телефоне, без сервера).
struct HomeView: View {
    private struct Load: Equatable { let offline: Bool; let scope: RecommendationScope }
    var active: Bool
    @Environment(\.scenePhase) private var scenePhase
    @AppStorage(LookKey.largeTypePreview) private var largeType = false
    @Environment(\.dynamicTypeSize) private var textSize
    @State private var shelfWidth: CGFloat = 0
    private var tiles: HomeTiles {
        HomeTiles(largeType: largeType, textSize: textSize, available: VisualBeta.enabled ? shelfWidth : nil)
    }
    @State private var clockEpoch = 0
    @Environment(PlaybackEngine.self) private var engine
    @Environment(ChromeState.self) private var chrome
    @Environment(Router.self) private var router
    @Environment(UpdateChecker.self) private var checker
    @Environment(LibraryStore.self) private var library
    @Environment(OfflineMode.self) private var offline
    @State private var showUpdate = false
    @State private var showModes = false
    @State private var showSections = false
    @State private var showMissed = false
    @AppStorage("home.sections") private var savedLayout = ""
    /// Тап по вкладке «Главная» (и по левому кругу свёрнутой панели) — наверх.
    @State private var scroll = ScrollPosition(idType: HomeSectionID.self)
    private var feed: HomeFeed { HomeFeed.shared }
    private var capsule: CapsuleStore { CapsuleStore.shared }
    private var history: PlayHistory { PlayHistory.shared }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 0) {
                header
                if !VisualBeta.enabled {
                    SonarField(active: active && !showModes && !showSections && !showMissed, playing: myWavePlaying && !offline.isOn, color: Theme.accent)
                        .frame(height: largeType ? 184 : 290)
                        .padding(.horizontal, -Sp.gutter)
                        .padding(.top, 4)
                }
                if offline.isOn {
                    // офлайн: без Sonar Mix, подборок и релизов — только то, что играет без сети
                    if HomeSectionLayout(savedLayout).visible.contains(.resume) { HomeResumeRow() }
                    OfflineHome()
                        .padding(.top, 6)
                        .transition(.opacity)
                } else {
                    online
                        .transition(.opacity)
                }
            }
            .onGeometryChange(for: CGFloat.self) { VisualBeta.enabled ? $0.size.width : 0 } action: { shelfWidth = $0 }
            .padding(.horizontal, Sp.gutter)
            .padding(.bottom, BottomChrome.rootListInset)
            .homeContent()
        }
        .scrollIndicators(.hidden)
        .homeReadingPosition($scroll)
        .onScrollGeometryChange(for: CGFloat.self) { $0.contentOffset.y + $0.contentInsets.top } action: { _, offset in
            if active { chrome.scrolled(to: offset) }
        }
        .onChange(of: router.topTick[.home]) {
            withAnimation(Motion.settle) { scroll.scrollTo(edge: .top) }
        }
        .pullRefresh(enabled: active && !offline.isOn, cancelOnExit: true) { await feed.refresh(force: true) }
        .animation(Motion.spring, value: engine.waveMode)
        .animation(Motion.spring, value: offline.isOn)
        .pageBackground()
        .task(id: Load(offline: offline.isOn, scope: feed.scope)) {
            feed.selectCurrent()
            capsule.refresh()
            if !offline.isOn {
                // A cold journal becomes known during this task, which may restart the task id.
                // The cancelled predecessor must release its job before the successor refreshes.
                while feed.loading {
                    do { try await Task.sleep(for: .milliseconds(100)) } catch { return }
                }
                guard !Task.isCancelled else { return }
                await feed.refresh()
            }
            guard !Task.isCancelled else { return }
            capsule.refresh()
        }
        .task(id: FirstArtistsStore.shared.selectedKey) {
            guard active, !offline.isOn else { return }
            // Старый запрос мог начаться до первого выбора; не менять очередь, дождаться только конца его работы.
            while feed.loading {
                do { try await Task.sleep(for: .milliseconds(100)) } catch { return }
            }
            if !Task.isCancelled { await feed.refresh() }
        }
        .onChange(of: library.liked.count) {
            capsule.refresh()
            if !offline.isOn { Task { await feed.refresh(); capsule.refresh() } }
        }
        .sheet(isPresented: $showModes) {
            WaveModeSheet()
                // В одной панели десять настроений и три группы фильтров. Сразу открываем её полностью.
                .presentationDetents([.large])
                .presentationContentInteraction(.scrolls)
                .presentationDragIndicator(.visible)
                .presentationCornerRadius(30)
                .presentationBackground(Theme.background)
        }
        .sheet(isPresented: $showMissed) {
            MissedReleasesSheet { group in
                showMissed = false
                let tracks = group.items.compactMap { $0.track }
                if group.kind == .album {
                    router.push(.album(ref: group.ref, title: group.title), on: .home, chrome: chrome)
                } else if !tracks.isEmpty {
                    engine.play(tracks, at: 0, context: "Новинки", tapped: true)
                }
            }
            .presentationDragIndicator(.visible)
            .presentationCornerRadius(30)
            .presentationBackground(Theme.background)
        }
        .onChange(of: AccountStore.shared.sessionStamp) { _, _ in showMissed = false }
        .sheet(isPresented: $showSections) {
            HomeSectionsSheet(saved: $savedLayout)
                .presentationDragIndicator(.visible)
                .presentationCornerRadius(30)
                .presentationBackground(Theme.background)
        }
        .sheet(isPresented: $showUpdate) {
            NavigationStack { UpdateView() }
                .presentationBackground(Theme.background)
        }
    }

    /// Главная с сетью: Sonar Mix, итоги, подборки, недавнее и релизы.
    private var online: some View {
        VStack(alignment: .leading, spacing: 0) {
            Group {
                if VisualBeta.enabled { visualMix } else { waveTitle }
            }
                // подсказка первого запуска: Главная открыта и на её корне (под другой вкладкой или вложенной страницей — нет)
                .onboardingTip("mix", active: active && router.depth(.home) == 0)
                .padding(.top, 6)
            ForEach(visibleSections, id: \.self) { section in
                VStack(alignment: .leading, spacing: 0) {
                    switch section {
                    case .recap: RecapInvite()
                    case .friends: FriendsNowStrip().padding(.top, 24)
                    case .community: CommunityEntry().padding(.top, Sp.s4)
                    case .server: HomeServerSection().padding(.top, 24)
                    case .resume: HomeResumeRow()
                    case .mixes: mixes.padding(.top, VisualBeta.enabled ? Sp.s2 : (largeType ? Sp.s5 : 34))
                    case .recent: recent.padding(.top, VisualBeta.enabled ? Sp.s2 : (largeType ? Sp.s5 : 34))
                    case .releases: releases.padding(.top, VisualBeta.enabled ? Sp.s3 : (largeType ? Sp.s5 : 30))
                    }
                }
                .homeSection(section)
            }
        }
    }

    // MARK: - Шапка и волна

    private var visibleSections: [HomeSectionID] {
        HomeSectionLayout.displayed(savedLayout).visible
    }

    private var visualMix: some View {
        VStack(alignment: .leading, spacing: Sp.s2) {
            VStack(alignment: .leading, spacing: 0) {
                Text(mixTitle).sonarFont(.h2, weight: .bold)
                if engine.waveMode == .own {
                    greeting.sonarFont(.small)
                } else {
                    Text(t(engine.waveMode.title)).sonarFont(.small)
                }
            }
            .foregroundStyle(Theme.text)
            .padding(.trailing, textSize.isAccessibilitySize ? 0 : 96)
            HStack(spacing: Sp.s3) {
                Button { engine.playMyWave() } label: {
                    HStack(spacing: Sp.s2) {
                        if engine.waveLoading { ProgressView().tint(Theme.background) }
                        else { SonarIcon(myWavePlaying ? .pause : .play, filled: true, size: 16) }
                        Text(t(myWavePlaying ? "Пауза" : "Слушать")).sonarFont(.body, weight: .semibold)
                    }
                    .padding(.horizontal, Sp.s4)
                    .frame(minHeight: 44)
                    .foregroundStyle(Theme.background)
                    .background(Theme.text, in: Capsule())
                }
                .accessibilityLabel(t(myWavePlaying ? "Пауза" : "Включить Sonar Mix"))
                Button { showModes = true } label: {
                    SonarIcon(.sliders, size: 20).foregroundStyle(Theme.text).visualTool()
                }
                .accessibilityLabel(t("Настроение Sonar Mix"))
            }
            .buttonStyle(PressableStyle())
        }
        .padding(.horizontal, Sp.s4)
        .padding(.vertical, Sp.s2)
        .frame(maxWidth: .infinity, minHeight: 108, alignment: .leading)
        .background(alignment: .trailing) {
            SonarField(active: active && !showModes && !showSections && !showMissed,
                       playing: myWavePlaying, color: Theme.text, step: 6)
                .frame(maxWidth: 200, maxHeight: 108)
                .mask(LinearGradient(colors: [.clear, .white, .white], startPoint: .leading, endPoint: .trailing))
                .opacity(textSize.isAccessibilitySize ? 0.15 : 0.9)
        }
        .background {
            RadialGradient(colors: [VisualBeta.accent.opacity(Theme.isLight ? 0.36 : 0.64), Theme.raised],
                           center: UnitPoint(x: 0.9, y: 0.58), startRadius: 0, endRadius: 265)
        }
        .clipShape(RoundedRectangle(cornerRadius: 22, style: .continuous))
    }

    private var header: some View {
        HStack {
            if VisualBeta.enabled {
                VisualPageTitle("Главная")
            } else {
                LogoMark(size: 34).foregroundStyle(Theme.accent)
                Spacer()
            }
            if !offline.isOn {
                Button { showSections = true } label: {
                    SonarIcon(.sortLines, size: VisualBeta.enabled ? 20 : 24)
                        .foregroundStyle(VisualBeta.enabled ? Theme.text : Theme.accent)
                        .frame(width: 44, height: 44).visualTool()
                }
                .buttonStyle(PressableStyle(scale: 0.88))
                .accessibilityLabel(t("Разделы Главной"))
            }
            Button {
                if checker.available != nil {
                    showUpdate = true
                } else {
                    router.say("Уведомлений пока нет")
                }
            } label: {
                SonarIcon(.bell, filled: !VisualBeta.enabled, size: VisualBeta.enabled ? 22 : 28)
                    .foregroundStyle(VisualBeta.enabled ? Theme.text : Theme.accent)
                    .overlay(alignment: .topTrailing) {
                        if checker.available != nil {
                            Circle().fill(Theme.danger).frame(width: 9, height: 9).offset(x: 2, y: -1)
                        }
                    }
                    .frame(width: 44, height: 44).visualTool()
            }
            .buttonStyle(PressableStyle(scale: 0.88))
            .accessibilityLabel("Уведомления")
        }
        .padding(.top, 8)
    }

    private var mixTitle: String {
        guard engine.waveMode == .own else { return "Sonar Mix" }
        let store = SettingsStore.shared
        let rap = store.string(MixOptions.genre) == "rap"
        let label: String
        switch store.string(MixOptions.language) {
        case "ru": label = rap ? "Рэп на русском" : "Русский"
        case "en": label = rap ? "Рэп на английском" : "Английский"
        default: label = rap ? "Рэп и хип-хоп" : ""
        }
        return label.isEmpty ? "Sonar Mix" : "Sonar Mix · " + t(label)
    }

    private var waveTitle: some View {
        VStack(alignment: .leading, spacing: largeType ? Sp.s2 : 0) {
            if largeType {
                greeting
                    .sonarFont(.display, weight: .black)
                    .foregroundStyle(Theme.text)
                    .fixedSize(horizontal: false, vertical: true)
            }
            waveActions
        }
    }

    private var waveActions: some View {
        let stacked = largeType && textSize.isAccessibilitySize
        let layout = stacked
            ? AnyLayout(VStackLayout(alignment: .leading, spacing: Sp.s2))
            : AnyLayout(HStackLayout(alignment: .center, spacing: Sp.s3))
        return layout {
            VStack(alignment: .leading, spacing: 6) {
                if largeType {
                    Text(mixTitle)
                        .sonarFont(.sub, weight: .semibold)
                        .foregroundStyle(Theme.textSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                } else {
                    Text(mixTitle)
                        .sonarFont(.display, weight: .black)
                        .foregroundStyle(Theme.text)
                        .lineLimit(2)
                        .minimumScaleFactor(0.7)
                    greeting
                        .sonarFont(.body)
                        .foregroundStyle(Theme.textSecondary)
                        .lineSpacing(2)
                }
                if engine.waveMode != .own {
                    Button { showModes = true } label: {
                        HStack(spacing: 6) {
                            SonarIcon(WaveModeSheet.icon(engine.waveMode), filled: true, size: 15)
                            Text(t(engine.waveMode.title))
                                .sonarFont(.small, weight: .semibold)
                        }
                        .foregroundStyle(Theme.accent)
                        .padding(.horizontal, 12)
                        .frame(minHeight: largeType ? Ctl.l : 30)
                        .background(Theme.accentSoft, in: Capsule())
                    }
                    .buttonStyle(PressableStyle())
                    .padding(.top, 4)
                    .transition(.scale(scale: 0.8, anchor: .leading).combined(with: .opacity))
                }
            }
            if !stacked { Spacer(minLength: Sp.s2) }
            waveButtons
        }
    }

    private var waveButtons: some View {
        HStack(spacing: Sp.s3) {
            // настроение Sonar Mix — отдельной шестерёнкой: долгое нажатие на поле никто не находил
            Button { showModes = true } label: {
                SonarIcon(.settings, size: 24)
                    .foregroundStyle(Theme.text)
                    .frame(width: 50, height: 50)
                    .background(Theme.raised, in: Circle())
            }
            .buttonStyle(PressableStyle(scale: 0.9))
            .accessibilityLabel(t("Настроение Sonar Mix"))
            Button {
                // сама ставит на паузу / продолжает, если Sonar Mix уже играет
                engine.playMyWave()
            } label: {
                ZStack {
                    if engine.waveLoading {
                        ProgressView().tint(Theme.accentInk).scaleEffect(1.2)
                    } else {
                        SonarIcon(myWavePlaying ? .pause : .play, filled: true, size: 34)
                            .foregroundStyle(Theme.accentInk)
                            .transition(.opacity)
                    }
                }
                    .frame(width: 70, height: 70)
                    .background(Theme.accent, in: Circle())
                    .shadow(color: Theme.glow.opacity(0.45), radius: 18, y: 6)
            }
            .buttonStyle(PressableStyle(scale: 0.9))
            .accessibilityLabel(myWavePlaying ? "Пауза" : "Включить Sonar Mix")
        }
    }

    /// Играет именно Sonar Mix (не «Волна по треку»).
    private var myWavePlaying: Bool {
        engine.isWave && engine.waveSeed == nil && engine.isPlaying
    }

    @ViewBuilder
    private var greeting: some View {
        if active, scenePhase == .active, router.depth(.home) == 0, !showModes, !showUpdate {
            TimelineView(.everyMinute) { clock in greetingText(clock.date) }
                .id(clockEpoch)
                .onReceive(NotificationCenter.default.publisher(for: UIApplication.significantTimeChangeNotification)) { _ in
                    clockEpoch &+= 1
                }
                .onReceive(NotificationCenter.default.publisher(for: NSNotification.Name.NSSystemTimeZoneDidChange)) { _ in
                    clockEpoch &+= 1
                }
        } else {
            greetingText(Date())
        }
    }

    private func greetingText(_ date: Date) -> Text {
        let local = SettingsStore.shared.string(LookKey.profileName).trimmingCharacters(in: .whitespacesAndNewlines)
        let account = AccountStore.shared.user?.displayName.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let name = local.isEmpty ? account : local
        let hello = t(Self.greetingKey(Calendar.autoupdatingCurrent.component(.hour, from: date)))
        var title = AttributedString(hello)
        if !name.isEmpty {
            title += AttributedString(", ")
            var accent = AttributedString(name)
            accent.foregroundColor = Theme.accent
            title += accent
        }
        return Text(title)
    }

    static func greetingKey(_ hour: Int) -> String {
        switch hour {
        case 5 ..< 12: "Доброе утро"
        case 12 ..< 18: "Добрый день"
        case 18 ..< 23: "Добрый вечер"
        default: "Доброй ночи"
        }
    }

    // MARK: - Подборки

    @ViewBuilder
    private var mixes: some View {
        let capsuleTracks = capsule.tracks, forYou = feed.forYou, discoveries = feed.discoveries
        let covers = Covers.shelfCollages([capsuleTracks, forYou, discoveries])
        if capsuleTracks.isEmpty, forYou.isEmpty, discoveries.isEmpty {
            if feed.loading {
                HStack(spacing: tiles.gap) {
                    MosaicPlaceholder(tiles: tiles)
                    if !largeType || textSize <= .xLarge {
                        MosaicPlaceholder(tiles: tiles)
                    }
                }
            } else {
                HintCard(icon: .heart, text: "Лайкни пару треков, и здесь появятся подборки «Для вас» и «Открытия»")
            }
        } else {
            if VisualBeta.enabled, !forYou.isEmpty {
                visualHeading("Для тебя") { router.push(.homeMix(.forYou), on: .home, chrome: chrome) }
                ForEach(Array(forYou.prefix(3).enumerated()), id: \.offset) { index, track in
                    TrackRow(track: track, playing: engine.current?.ref == track.ref) {
                        engine.play(forYou, at: index, context: "Для тебя", tapped: true)
                    }
                }
            }
            if !VisualBeta.enabled || !capsuleTracks.isEmpty || !discoveries.isEmpty {
            ScrollView(.horizontal) {
                HStack(alignment: .top, spacing: tiles.gap) {
                    if !capsuleTracks.isEmpty {
                        MosaicCard(title: t("Капсула дня"), subtitle: feed.subtitle(capsuleTracks), tracks: capsuleTracks, tiles: tiles, covers: covers[0]) {
                            router.push(.homeMix(.capsule), on: .home, chrome: chrome)
                        }
                        .cascade(0)
                    }
                    if !VisualBeta.enabled, !forYou.isEmpty {
                        // как на ПК: карточка открывает подборку, «Слушать» — на её странице
                        MosaicCard(title: "Для вас", subtitle: feed.subtitle(forYou), tracks: forYou, tiles: tiles, covers: covers[1]) {
                            router.push(.homeMix(.forYou), on: .home, chrome: chrome)
                        }
                        .cascade(1)
                    }
                    if !discoveries.isEmpty {
                        MosaicCard(title: "Открытия", subtitle: feed.subtitle(discoveries), tracks: discoveries, tiles: tiles, covers: covers[2]) {
                            router.push(.homeMix(.discoveries), on: .home, chrome: chrome)
                        }
                        .cascade(2)
                    }
                }
                .scrollTargetLayout()
            }
            .scrollIndicators(.hidden)
            .scrollClipDisabled()
            .scrollTargetBehavior(.viewAligned)
            .padding(.top, VisualBeta.enabled && !forYou.isEmpty ? Sp.s4 : 0)
            }
        }
    }

    private func visualHeading(_ key: String, open: @escaping () -> Void) -> some View {
        Button(action: open) {
            HStack(spacing: 5) {
                Text(t(key)).sonarFont(.h2, weight: .bold).foregroundStyle(Theme.text)
                SonarIcon(.chevronRight, size: 18).foregroundStyle(Theme.textSecondary)
            }.frame(minHeight: 44)
        }
        .buttonStyle(PressableStyle())
    }

    // MARK: - Недавнее

    @ViewBuilder
    private var recent: some View {
        let tracks = Array(history.recent.prefix(16))
        if !tracks.isEmpty {
            if VisualBeta.enabled {
                VStack(alignment: .leading, spacing: Sp.s1) {
                    visualHeading("Недавнее") { router.push(.recent, on: .home, chrome: chrome) }
                    ScrollView(.horizontal) {
                        LazyHStack(alignment: .top, spacing: tiles.gap) {
                            ForEach(Array(tracks.enumerated()), id: \.offset) { index, track in
                                Button {
                                    engine.play(tracks, at: index, context: "Недавнее", tapped: true)
                                } label: {
                                    VStack(alignment: .leading, spacing: 3) {
                                        CoverImage(url: track.coverURL, cornerRadius: 10)
                                            .frame(width: tiles.side, height: tiles.side).padding(.bottom, 4)
                                        Text(verbatim: track.title).sonarFont(.small, weight: .semibold)
                                            .foregroundStyle(Theme.text).lineLimit(tiles.titleLines == nil ? nil : 2)
                                        Text(verbatim: track.artist).sonarFont(.meta)
                                            .foregroundStyle(Theme.textSecondary).lineLimit(tiles.titleLines)
                                    }.frame(width: tiles.side, alignment: .leading)
                                }
                                .buttonStyle(PressableStyle())
                            }
                        }.scrollTargetLayout()
                    }.scrollClipDisabled().scrollIndicators(.hidden).scrollTargetBehavior(.viewAligned)
                }
            } else {
                RecentPager(tracks: tracks, largeType: largeType) {
                    router.push(.recent, on: .home, chrome: chrome)
                }
            }
        }
    }

    // MARK: - Релизы

    @ViewBuilder
    private var releases: some View {
        if !feed.releases.isEmpty || !PlaylistStore.shared.artists.isEmpty {
            VStack(alignment: .leading, spacing: 14) {
                HStack {
                    Text("Релизы")
                        .sonarFont(largeType ? .h2 : .sub, weight: largeType ? .bold : .semibold)
                        .foregroundStyle(Theme.text)
                    Spacer()
                    Button(t("Пропущенные релизы")) { showMissed = true }
                        .sonarFont(.small, weight: .semibold)
                        .foregroundStyle(Theme.accent)
                        .frame(minHeight: 44)
                }
                ScrollView(.horizontal) {
                    HStack(alignment: .top, spacing: tiles.gap) {
                        ForEach(Array(feed.releases.prefix(20).enumerated()), id: \.element.ref) { index, album in
                            ReleaseCard(album: album, tiles: tiles) {
                                router.push(.album(ref: album.ref, title: album.title), on: .home, chrome: chrome)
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
    }
}

/// Одинаковые размеры у заглушки, подборки и релиза. При крупном системном
/// шрифте отдаём тексту больше ширины даже в плотной сетке.
@MainActor
struct HomeTiles {
    var largeType = false
    var textSize: DynamicTypeSize = .large

    var available: CGFloat?
    var gap: CGFloat { available != nil || largeType ? Sp.s3 : Sp.s4 }
    var side: CGFloat {
        if let available {
            // На обычном экране видны три обложки, при большом тексте нужны более широкие подписи.
            let count: CGFloat = textSize.isAccessibilitySize ? 1 : (largeType || textSize > .xLarge ? 2 : 3)
            let width = available > 0 ? available : 350
            return min(count == 3 ? 124 : 200, max(44, floor((width - (count - 1) * gap) / count)))
        }
        guard largeType else { return MosaicCard.side }
        if textSize.isAccessibilitySize { return MosaicCard.side + Sp.s8 }
        return textSize > .xLarge ? MosaicCard.side : MosaicCard.side - Sp.s5
    }
    var titleLines: Int? { largeType ? (textSize.isAccessibilitySize ? nil : 2) : 1 }
}

/// Подборка: мозаика из четырёх обложек, название широким шрифтом, первые артисты.
struct MosaicCard: View {
    let title: String
    let subtitle: String
    let tracks: [Track]
    var tiles = HomeTiles()
    var covers: [String]? = nil
    let action: @MainActor () -> Void

    static let side: CGFloat = 158

    var body: some View {
        Button(action: action) {
            VStack(alignment: .leading, spacing: 6) {
                PlaylistCollage(covers: covers ?? Covers.collage(tracks), cornerRadius: VisualBeta.enabled ? 10 : 18)
                    .frame(width: tiles.side, height: tiles.side)
                    .padding(.bottom, tiles.largeType ? Sp.s1 : 8)
                Text(title)
                    .sonarFont(VisualBeta.enabled ? .body : .sub, weight: VisualBeta.enabled ? .semibold : .heavy)
                    .foregroundStyle(Theme.text)
                    .lineLimit(VisualBeta.enabled && !tiles.largeType ? 2 : tiles.titleLines)
                Text(subtitle)
                    .sonarFont(.small)
                    .foregroundStyle(Theme.textSecondary)
                    .lineLimit(1)
            }
            .frame(width: tiles.side, alignment: .leading)
            .contentShape(Rectangle())
        }
        .buttonStyle(PressableStyle(scale: 0.96))
    }
}

/// Заглушка подборки, пока грузится: мягко мерцает.
struct MosaicPlaceholder: View {
    var tiles = HomeTiles()
    @State private var dim = false

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            RoundedRectangle(cornerRadius: 18, style: .continuous)
                .fill(Theme.raised)
                .frame(width: tiles.side, height: tiles.side)
            Capsule().fill(Theme.raised).frame(width: 90, height: 14)
            Capsule().fill(Theme.raised).frame(width: 130, height: 12)
        }
        .opacity(dim ? 0.45 : 0.9)
        .onAppear {
            withAnimation(.easeInOut(duration: 0.9).repeatForever(autoreverses: true)) { dim = true }
        }
    }
}

/// Подсказка вместо пустого раздела.
struct HintCard: View {
    let icon: IconName
    let text: String

    var body: some View {
        HStack(spacing: 14) {
            SonarIcon(icon, filled: true, size: 26)
                .foregroundStyle(Theme.accent)
            Text(text)
                .sonarFont(.small)
                .foregroundStyle(Theme.textSecondary)
                .fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: 0)
        }
        .padding(18)
        .background(Theme.raised.opacity(0.6), in: RoundedRectangle(cornerRadius: 22, style: .continuous))
        .transition(.opacity.combined(with: .scale(scale: 0.98)))
    }
}

/// «Недавнее ›» — страницы по четыре трека, листаются вбок, справа точки страниц.
struct RecentPager: View {
    let tracks: [Track]
    var largeType = false
    let openAll: @MainActor () -> Void
    @Environment(PlaybackEngine.self) private var engine
    @State private var page: Int? = 0

    private var pages: [[Track]] {
        stride(from: 0, to: tracks.count, by: 4).map { Array(tracks[$0 ..< min($0 + 4, tracks.count)]) }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Button(action: openAll) {
                    HStack(spacing: 8) {
                        Text("Недавнее")
                            .sonarFont(largeType ? .h2 : .sub, weight: largeType ? .bold : .semibold)
                        SonarIcon(.chevronRight, size: 22)
                            .foregroundStyle(Theme.textSecondary)
                    }
                    .foregroundStyle(Theme.text)
                    .frame(minHeight: largeType ? Ctl.l : nil)
                    .contentShape(Rectangle())
                }
                .buttonStyle(PressableStyle())
                Spacer()
                if pages.count > 1 {
                    PageDots(count: pages.count, current: page ?? 0)
                }
            }
            ScrollView(.horizontal) {
                HStack(alignment: .top, spacing: 0) {
                    ForEach(Array(pages.enumerated()), id: \.offset) { index, list in
                        VStack(spacing: 4) {
                            ForEach(Array(list.enumerated()), id: \.element.ref) { row, track in
                                // свайп вбок листает страницы «Недавнего», а не жест строки
                                TrackRow(track: track, playing: engine.current?.ref == track.ref, swipes: false) {
                                    engine.play(tracks, at: index * 4 + row, context: "Недавнее", tapped: true)
                                }
                            }
                            Spacer(minLength: 0)
                        }
                        .padding(.horizontal, Sp.gutter)
                        .containerRelativeFrame(.horizontal)
                        .id(index)
                    }
                }
                .scrollTargetLayout()
            }
            .scrollIndicators(.hidden)
            .scrollTargetBehavior(.paging)
            .scrollPosition(id: $page)
            .padding(.horizontal, -Sp.gutter)
        }
    }
}

/// Точки страниц: текущая — вытянутая капсула.
struct PageDots: View {
    let count: Int
    let current: Int

    var body: some View {
        HStack(spacing: 5) {
            ForEach(0 ..< count, id: \.self) { i in
                Capsule()
                    .fill(i == current ? Theme.text : Theme.textTertiary.opacity(0.6))
                    .frame(width: i == current ? 22 : 7, height: 7)
            }
        }
        .animation(Motion.spring, value: current)
    }
}

/// Релиз: обложка и название, под ней артист.
struct ReleaseCard: View {
    let album: Album
    var tiles = HomeTiles()
    let action: @MainActor () -> Void

    var body: some View {
        Button(action: action) {
            VStack(alignment: .leading, spacing: 4) {
                CoverImage(url: album.coverURL, cornerRadius: VisualBeta.enabled ? 10 : 18)
                    .frame(width: tiles.side, height: tiles.side)
                    .padding(.bottom, 6)
                Text(album.title)
                    .sonarFont(.body, weight: tiles.largeType ? .bold : .semibold)
                    .foregroundStyle(Theme.text)
                    .lineLimit(tiles.titleLines)
                Text(album.artist)
                    .sonarFont(.small)
                    .foregroundStyle(Theme.textSecondary)
                    .lineLimit(1)
            }
            .frame(width: tiles.side, alignment: .leading)
            .contentShape(Rectangle())
        }
        .buttonStyle(PressableStyle(scale: 0.96))
    }
}

enum HomeSectionID: String, CaseIterable {
    case recap, friends, community, server, resume, mixes, recent, releases

    var label: (String, IconName) {
        switch self {
        case .recap: ("Итоги", .calendar)
        case .friends: ("Сейчас слушают друзья", .userHeart)
        case .community: ("Сообщество", .user)
        case .server: ("Чарты Sonar", .chart)
        case .resume: ("Продолжить", .play)
        case .mixes: ("Для тебя", .wave)
        case .recent: ("Недавнее", .history)
        case .releases: ("Свежие релизы", .disc)
        }
    }
}

struct HomeSectionLayout {
    private(set) var order: [HomeSectionID]
    var hidden: Set<HomeSectionID>

    static func displayed(_ saved: String) -> Self {
        if VisualBeta.enabled && saved.isEmpty { return Self("recent,mixes") }
        return Self(saved)
    }

    init(_ saved: String = "") {
        let parts = saved.split(separator: "|", maxSplits: 1, omittingEmptySubsequences: false)
        func parse(_ part: Substring) -> [HomeSectionID] {
            part.split(separator: ",").compactMap { HomeSectionID(rawValue: String($0)) }
        }
        var seen = Set<HomeSectionID>()
        order = (parse(parts.first ?? "") + HomeSectionID.allCases).filter { seen.insert($0).inserted }
        hidden = parts.count == 2 ? Set(parse(parts[1])) : []
    }

    var visible: [HomeSectionID] { order.filter { !hidden.contains($0) } }
    var encoded: String {
        order.map(\.rawValue).joined(separator: ",") + "|" + hidden.map(\.rawValue).sorted().joined(separator: ",")
    }

    mutating func reorder(_ indices: IndexSet, to destination: Int) {
        order.move(fromOffsets: indices, toOffset: destination)
    }

    mutating func move(_ id: HomeSectionID, by step: Int) {
        guard let from = order.firstIndex(of: id), order.indices.contains(from + step) else { return }
        order.remove(at: from)
        order.insert(id, at: from + step)
    }
}

struct HomeSectionsSheet: View {
    @Binding var saved: String
    @Environment(\.dynamicTypeSize) private var size
    @Environment(\.dismiss) private var dismiss
    private var layout: HomeSectionLayout { HomeSectionLayout.displayed(saved) }

    private func edit(_ body: (inout HomeSectionLayout) -> Void) {
        var next = layout
        body(&next)
        saved = next.encoded
    }

    var body: some View {
        VStack(spacing: Sp.s2) {
            HStack {
                Text(t("Разделы Главной")).sonarFont(.sub, weight: .semibold).foregroundStyle(Theme.text)
                Spacer()
                CircleButton(icon: .close, size: 44, label: t("Закрыть")) { dismiss() }
            }
            .padding(.horizontal, Sp.gutter)
            .padding(.top, Sp.s5)
            if VisualBeta.enabled {
                List {
                    ForEach(layout.order, id: \.self) { id in
                        Toggle(isOn: Binding(get: { !layout.hidden.contains(id) }, set: { visible in
                            edit { state in
                                if visible { state.hidden.remove(id) } else { state.hidden.insert(id) }
                            }
                        })) {
                            HStack(spacing: Sp.s3) {
                                SonarIcon(id.label.1, size: 21).foregroundStyle(VisualBeta.accent)
                                Text(t(id.label.0)).sonarFont(.body).fixedSize(horizontal: false, vertical: true)
                            }
                        }
                        .tint(VisualBeta.accent)
                        .frame(minHeight: 44)
                        .accessibilityAction(named: Text(t("Выше"))) { edit { $0.move(id, by: -1) } }
                        .accessibilityAction(named: Text(t("Ниже"))) { edit { $0.move(id, by: 1) } }
                        .listRowBackground(Theme.raised)
                    }
                    .onMove { offsets, target in edit { $0.reorder(offsets, to: target) } }
                    Button(t("Вернуть по умолчанию")) { saved = "" }
                        .frame(maxWidth: .infinity, minHeight: 44)
                        .foregroundStyle(VisualBeta.accent)
                        .listRowBackground(Color.clear)
                }
                .listStyle(.insetGrouped)
                .scrollContentBackground(.hidden)
                .environment(\.editMode, .constant(.active))
            } else {
                ScrollView {
                    VStack(spacing: Sp.s2) {
                        ForEach(layout.order, id: \.self) { id in
                            let title = t(id.label.0)
                            let row = size.isAccessibilitySize ? AnyLayout(VStackLayout()) : AnyLayout(HStackLayout(spacing: 0))
                            row {
                                SystemToggle(icon: id.label.1, title: title, isOn: Binding(
                                    get: { !layout.hidden.contains(id) },
                                    set: { visible in
                                        edit { state in
                                            if visible { state.hidden.remove(id) } else { state.hidden.insert(id) }
                                        }
                                    }
                                ))
                                HStack(spacing: Sp.s1) {
                                    moveButton(id, title, up: true)
                                    moveButton(id, title, up: false)
                                }
                            }
                        }
                        SecondaryButton(title: t("Вернуть по умолчанию")) { saved = "" }
                            .padding(Sp.gutter)
                    }
                    .padding(.trailing, Sp.s3)
                }
            }
        }
    }

    private func moveButton(_ id: HomeSectionID, _ title: String, up: Bool) -> some View {
        let edge = id == (up ? layout.order.first : layout.order.last)
        return CircleButton(icon: up ? .arrowUp : .arrowDown, size: 44, iconSize: 18,
                            label: t(up ? "Выше · {name}" : "Ниже · {name}", ["name": title])) {
            edit { $0.move(id, by: up ? -1 : 1) }
        }
        .disabled(edge)
        .opacity(edge ? 0.4 : 1)
    }
}

/// Возобновляет текущую деку с её секундой. Переход к сервису или повторная сборка очереди не нужны.
private struct HomeResumeRow: View {
    @Environment(PlaybackEngine.self) private var engine

    var body: some View {
        if let card = engine.homeContinuation {
            Button { engine.continueFromHome(card) } label: {
                HStack(spacing: Sp.s3) {
                    CoverImage(url: card.track.coverURL, cornerRadius: Sp.s2)
                        .frame(width: Ctl.l, height: Ctl.l)
                        .accessibilityHidden(true)
                    VStack(alignment: .leading, spacing: Sp.s1) {
                        Text(t("Продолжить")).sonarFont(.small, weight: .semibold)
                        Text(card.track.title + " · " + card.track.artist)
                            .sonarFont(.body, weight: .medium)
                        Text(card.title + " · " + t("Трек {n} из {total}", ["n": String(card.row), "total": String(card.total)]))
                            .sonarFont(.meta).foregroundStyle(Theme.textSecondary)
                    }
                    .fixedSize(horizontal: false, vertical: true)
                    .multilineTextAlignment(.leading)
                    Spacer(minLength: 0)
                    SonarIcon(.play, filled: true, size: 22)
                        .foregroundStyle(Theme.accentInk).frame(width: Ctl.m, height: Ctl.m)
                        .background(Theme.accent, in: Circle()).accessibilityHidden(true)
                }
                .padding(Sp.s3)
                .foregroundStyle(Theme.text)
                .background(Theme.raised, in: RoundedRectangle(cornerRadius: Sp.s4, style: .continuous))
                .contentShape(Rectangle())
            }
            .buttonStyle(PressableStyle(scale: 0.98))
            .padding(.top, Sp.s4)
        }
    }
}
