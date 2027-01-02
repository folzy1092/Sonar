import SwiftUI
import UIKit
import MediaPlayer

/// Полный плеер: сверху ⌄ · контекст «❤ Любимые ⤮» · ⋮, обложка на весь
/// фон с затемнением к низу, название и исполнитель (выделяются и копируются), ползунок, время и «Далее»,
/// транспорт без капсулы (повтор · назад · пауза · вперёд · перемешать), под ним одна капсула значков
/// ♥ ＋ Т эквалайзер «1×» (PLAYER_D4 §2.1). Свайп вниз закрывает.
///
/// Вид — Профиль → Вид плеера (`player.*`): стиль (квадрат / пластинка), фон, выравнивание
/// названия, ползунок, кнопка «играть», аватарки артистов. Свайп вбок и двойной / тройной тап по обложке —
/// Профиль → Жесты (`gestures.player.*`, `gestures.cover.*`).
struct FullPlayerView: View {
    @AppStorage(LookKey.largeTypePreview) private var largeType = false
    @Environment(PlaybackEngine.self) private var engine
    @Environment(LibraryStore.self) private var library
    @Environment(SettingsStore.self) private var settings
    /// Плеер закрывает флаг в Router, а не `dismiss` окружения — тот в этом месте не срабатывал (плеер не закрывался).
    @Environment(Router.self) private var router
    /// Куда ушёл последний свайп по обложке: −1 — влево (новая обложка приходит справа), 1 — вправо. Ставится ещё под
    /// пальцем, до смены трека: убираемая обложка берёт направление из последней отрисовки.
    @State private var flipDir: CGFloat = -1
    /// Палец на экране: GestureState сам гаснет и при прерванном жесте (без onEnded) — тогда сдвиг вниз возвращаем сами.
    @State private var swipeIntent = SwipeIntent.undecided
    @GestureState private var dragging = false
    @GestureState private var headerDragging = false
    /// Тап по обложке — пауза: обложка чуть сжимается и возвращается.
    @State private var tapSqueeze = false
    @State private var coverTapSequence = CoverTapSequence()
    @State private var coverTapTask: Task<Void, Never>?
    @Environment(\.coverTransit) private var transit
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    /// Где обложка — свайп вбок считается, только если начат на ней.
    @State private var coverFrame: CGRect = .zero
    /// Размер всего плеера (экран без системных полос) — от него, а не от обложки, считается поле колонки под ней.
    /// Поле от обложки качало раскладку по кругу (уже колонка → название в две строки → ниже обложка → шире поле → …):
    /// плеер вис на открытии, вылеты 0x8BADF00D 2026-12-06/07, сборки 1107 и 1108.
    @State private var playerSize: CGSize = .zero
    /// Нижняя безопасная зона плеера: на экранах без неё (iPhone SE) капсула значков не уходит вниз за край.
    @State private var safeBottom: CGFloat = 0
    /// Большое сердце по двойному тапу.
    @State private var likeBurst = 0
    @State private var burstShown = false
    /// Пластинка: угол, накопленный до последней паузы, и когда снова закрутилась.
    @State private var spinBase: Double = 0
    @State private var spinStart: Date?

    private var style: PlayerStyle { .current(settings) }
    @State private var scrubbing = PlayerScrubReadout()
    @State private var dialogs = PlayerDialogs()
    @State private var columnsWidth: CGFloat = 0
    @Environment(\.horizontalSizeClass) private var sizeClass
    @Environment(\.dynamicTypeSize) private var dynamicType
    @State private var queuePanel = QueueSheet.Panel()

    private var sidebarWidth: CGFloat {
        guard dialogs.source != .queue, dialogs.source != .footer else { return 0 }
        return PlayerColumnWidth.queue(window: columnsWidth, regular: sizeClass == .regular,
                                       largeText: largeType || dynamicType.isAccessibilitySize)
    }

    @AccessibilityFocusState(for: .voiceOver) private var entryFocus: PlayerDialogs.Source?
    @Environment(\.accessibilityVoiceOverEnabled) private var voiceOver
    @State private var timeRowHeight = PlayerMetrics.Bottom.timeRowHeight
    /// Звук — одна панель для эквалайзера и сведения, четвёртая кнопка капсулы.
    @State private var soundPanel = PlayerSoundPanelState()
    @State private var dragDown: CGFloat = 0
    /// Текст песни на весь экран (`IMG_6787..6790`); держится между открытиями плеера.
    @AppStorage("player.lyrics_open") private var showLyrics = false
    /// Кнопки спрятаны: текст открыт, экран не трогали ~2,5 с, и сменилась строка.
    @State private var chromeHidden = false
    @State private var lastTouch = Date()
    @State private var readingTools = false
    @State private var cardPickLyrics: Lyrics?
    @State private var cardPickOwner: ListeningSession?
    @State private var cardPickGeneration: Int?
    /// Т зажата — кнопка чуть проседает, как остальные.
    @State private var lyricsPressed = false
    @Environment(ChromeState.self) private var chrome

    var lyricsStore: LyricsStore = .shared
    var body: some View {
        Group {
            if RemoteControl.shared.isActive {
                RemotePlayerView(showDevices: Binding(get: { dialogs.source == .devices }, set: { show in
                    if show { present(.devices, from: .devices) }
                }))
                    .transition(.opacity)
            } else {
                PlayerColumns(queueWidth: sidebarWidth) {
                    localPlayer
                } queue: {
                    QueueSheet(panel: queuePanel, embedded: true)
                        .background { PlayerSurfaceFill(shape: Rectangle(), role: .queue) }
                }
                .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { columnsWidth = $0 }
                .onChange(of: sidebarWidth) { old, width in
                    // Продолжить незавершённое действие в обычной шторке при сужении Split View.
                    if old > 0, width == 0, !dialogs.busy, queuePanel.engaged {
                        queuePanel.requestedFocus = queuePanel.lastFocus
                        present(.queue, from: showLyrics ? .footer : .queue)
                    }
                }
                .transition(.opacity)
            }
        }
        .animation(.easeInOut(duration: 0.35), value: RemoteControl.shared.isActive)
        .onAppear { Haptics.preparePlayer() }
        .accessibilityAction(.escape, close)
        .sheet(item: $dialogs.route, onDismiss: dialogDismissed, content: playerDialog)
        .onChange(of: AccountStore.shared.sessionStamp) { _, _ in
            dialogs.route = nil
            queuePanel = QueueSheet.Panel()
            entryFocus = nil
        }
        .onChange(of: RemoteControl.shared.isActive) { _, _ in dialogs.route = nil }
    }

    private func present(_ content: PlayerDialogs.Content, from source: PlayerDialogs.Source) {
        guard swipeIntent.canPresentPlayerSheet(dragging: dragging || headerDragging, presenting: dialogs.busy),
              dialogs.present(content, from: source) else { return }
        cancelCoverTaps()
        touched()
        dragDown = 0
        entryFocus = nil
        if case .sound = content { soundPanel.open() }
    }

    private func dialogDismissed() {
        guard let origin = dialogs.dismissed() else { return }
        soundPanel.isPresented = false
        if origin == .queue || origin == .footer {
            queuePanel.lastFocus = nil
            queuePanel.requestedFocus = nil
            queuePanel.showingShelf = false
            queuePanel.editingName = false
            queuePanel.savedQueue = nil
        }
        guard router.playerOpen, !RemoteControl.shared.isActive else { return }
        touched()
        guard voiceOver, !LyricPick.shared.on else { return }
        switch origin {
        case .devices: break
        case .footer where footerTrack == nil: entryFocus = showLyrics ? .lyrics : .queue
        case .chip where engine.ownSoundParts == nil: entryFocus = .speed
        default: entryFocus = origin
        }
    }

    private func openLyricsMenu() {
        if let track = engine.current { present(.lyrics(track), from: .lyrics) }
    }

    @ViewBuilder
    private func playerDialog(_ route: PlayerDialogs.Route) -> some View {
        switch route.content {
        case .devices:
            DevicePickerSheet()
                .presentationDetents([.medium, .large])
                .presentationDragIndicator(.visible)
                .presentationCornerRadius(30)
                .presentationBackground(Theme.background)
        case .lyrics(let track):
            LyricsMenuSheet(track: track) {
                guard dialogs.close(route.id), engine.current?.ref == track.ref else { return }
                startPick()
            }
            .presentationDetents([.fraction(0.7), .large])
            .presentationContentInteraction(.scrolls)
            .presentationDragIndicator(.visible)
            .presentationCornerRadius(30)
            .presentationBackground(Theme.background)
        case .card(let request):
            LyricCardSheet(request: request)
                .presentationDetents([.large])
                .presentationDragIndicator(.visible)
                .presentationCornerRadius(30)
                .presentationBackground(Theme.background)
        case .track(let item):
            TrackSheet(item: item, fromFullPlayer: true, onLyricCard:
                lyricsStore.trackRef == engine.current?.ref &&
                lyricsStore.lyrics?.lines.contains(where: LyricPick.eligible) == true ? {
                    guard dialogs.close(route.id), engine.current?.ref == lyricsStore.trackRef else { return }
                    startPick()
                } : nil)
        case .add(let track):
            AddToPlaylistSheet(tracks: [track]) { message in
                guard dialogs.close(route.id) else { return }
                engine.message = message
            }
            .presentationDetents([.medium, .large])
            .presentationDragIndicator(.visible)
            .presentationCornerRadius(30)
            .presentationBackground(Theme.background)
        case .queue:
            QueueSheet(panel: queuePanel)
                .presentationDetents([.large])
                .presentationBackground { PlayerSurfaceFill(shape: Rectangle(), role: .queue) }
        case .speed:
            SpeedSheet()
                .presentationDetents([.height(PlayerMetrics.Sheets.speedHeight), .large])
                .presentationBackground(.ultraThinMaterial)
        case .sound:
            PlayerSoundPanel(selection: $soundPanel.selection)
                .soundPanelPresentation()
        }
    }

    // Отдельные opaque View ограничивают размер выражения для компилятора SwiftUI.
    private var localPlayerInteractiveSurface: some View {
        ZStack {
            if showLyrics {
                lyricsBackground
                    .transition(.opacity)
                lyricsLayer
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .clipped()
                    .transition(.opacity)
            } else if style == .large {
                background
                    .transition(.opacity)
            } else {
                backdrop
                    .transition(.opacity)
            }
            playerControls
        }
        .coordinateSpace(.named(Self.contentSpace))
        // размер всего плеера не зависит от того, что внутри, — поле колонки от него без обратной связи
        .onGeometryChange(for: CGSize.self) { $0.size } action: { playerSize = $0 }
        .onGeometryChange(for: CGFloat.self) { $0.safeAreaInsets.bottom } action: { safeBottom = $0 }
        .offset(y: max(0, dragDown))
        .gesture(
            // вниз — закрыть; вбок по обложке — жест из настроек (следующий / предыдущий / лайк)
            DragGesture(coordinateSpace: .named(Self.viewportSpace))
                .updating($dragging) { _, state, _ in state = true }
                .onChanged { value in
                    let dx = value.translation.width, dy = value.translation.height
                    swipeIntent.begin(x: value.startLocation.x, dx: dx, dy: dy,
                                      horizontal: onCover(value.startLocation) && !showLyrics, vertical: true)
                    if swipeIntent == .carousel {
                        // вбок по обложке ничего не едет и соседний трек не виден: засчитанный свайп сменит трек
                        // коротким сдвигом с затуханием (просьба владельца 2026-12-15); тут только запоминаем сторону
                        flipDir = dx < 0 ? -1 : 1
                        dragDown = 0
                    } else {
                        dragDown = swipeIntent == .sheet ? dy : 0
                    }
                }
                .onEnded { value in
                    let dx = value.translation.width, dy = value.translation.height
                    defer { swipeIntent = .undecided }
                    if swipeIntent == .carousel, onCover(value.startLocation), !showLyrics, abs(dx) > abs(dy) * 1.4 {
                        coverReleased(dx: dx, predicted: value.predictedEndTranslation.width)
                        settlePlayer()
                        return
                    }
                    if swipeIntent == .sheet, dy > 140, dy > abs(dx) * 1.2 {
                        close()
                        return
                    }
                    // не дотянули — плеер возвращается пружиной (единственная анимация здесь)
                    settlePlayer()
                },
            // в тексте вертикальный жест — прокрутка строк, закрывать плеер нельзя
            including: showLyrics ? .subviews : .all
        )
        // Жест измеряется в неподвижной рамке после offset, а обложка — внутри сдвигаемого содержимого.
        // В покое системы совпадают, поэтому начало свайпа проверяется по исходной рамке обложки.
        .coordinateSpace(.named(Self.viewportSpace))
        .onChange(of: dragging || headerDragging) { _, now in
            if now {
                transit?.cancel()
                cancelCoverTaps()
                return
            }
            swipeIntent = .undecided
            // жест прервали без onEnded (смена трека, системный жест) — плеер на место
            Task {
                guard router.playerOpen, !dragging, !headerDragging, dragDown != 0 else { return }
                settlePlayer()
            }
        }
        .animation(.easeInOut(duration: 0.45), value: showLyrics)
        .animation(.easeInOut(duration: 0.6), value: chromeHidden)
    }

    private var localPlayerLyricsLifecycle: some View {
        localPlayerInteractiveSurface
        .task(id: engine.current?.ref) {
            if let track = engine.current { await lyricsStore.load(for: track) }
            // Нужна только первая запись после текущей, не массив всех следующих треков.
            let pos = engine.pos
            if !Task.isCancelled, engine.order.indices.contains(pos),
               let next = engine.order.dropFirst(pos + 1).first, engine.tracks.indices.contains(next) {
                await lyricsStore.preload(engine.tracks[next])
            }
        }
        .onChange(of: lyricsStore.translationMessage) { _, message in
            if let message {
                engine.message = t(message)
                lyricsStore.translationMessage = nil
            }
        }
        .onChange(of: showLyrics) { _, open in
            cancelCoverTaps()
            if !open {
                chromeHidden = false
                readingTools = false
                LyricPick.shared.cancel()
            }
            lastTouch = Date()
        }
        // другой трек — выбранные строки уже не его
        .onChange(of: engine.current?.ref) { _, _ in
            readingTools = false
            LyricPick.shared.cancel()
        }
        .onChange(of: coverPlaybackKey) { _, _ in cancelCoverTaps() }
        .onChange(of: lyricsStore.lyrics) { _, _ in LyricPick.shared.cancel() }
        .onChange(of: engine.timelineGeneration) { _, _ in LyricPick.shared.cancel() }
        .onChange(of: ListeningSession.current) { _, _ in LyricPick.shared.cancel() }
        .onChange(of: LyricPick.shared.on) { _, on in
            if !on {
                cardPickLyrics = nil
                cardPickOwner = nil
                cardPickGeneration = nil
            }
        }
    }

    private var localPlayer: some View {
        localPlayerLyricsLifecycle
        .onChange(of: coverTapBindings) { _, _ in cancelCoverTaps() }
        .onChange(of: style) { _, _ in cancelCoverTaps() }
        .onDisappear {
            cancelCoverTaps()
            LyricPick.shared.cancel()
        }
        // Одна отменяемая задача вместо опроса дважды в секунду весь трек.
        .task(id: idleDeadline) {
            guard let deadline = idleDeadline else { return }
            do { try await Task.sleep(for: .seconds(max(0, deadline.timeIntervalSinceNow))) }
            catch { return }
            guard !Task.isCancelled, idleDeadline == deadline else { return }
            chromeHidden = true
        }
        .statusBarHidden(showLyrics && chromeHidden)
        .persistentSystemOverlays(showLyrics && chromeHidden ? .hidden : .automatic)
        .onChange(of: voiceOver) { _, _ in touched() }
        .playerToast()
        .animation(.easeInOut(duration: 0.45), value: style)
        .onChange(of: engine.isPlaying, initial: true) { _, playing in
            // пластинка: пауза — замирает на месте, а не прыгает
            if playing {
                spinStart = Date()
            } else if let start = spinStart {
                spinBase += Date().timeIntervalSince(start) * Self.spinSpeed
                spinStart = nil
            }
        }
    }

    private var playerControls: some View {
        ZStack {
            // верх экрана — смахнуть вниз, чтобы свернуть (и в тексте, где вертикаль листает строки);
            // тап сюда, пока шапка спрятана, только возвращает кнопки — в строку не проваливается
            Color.clear
                .frame(height: Self.closeZone)
                .contentShape(Rectangle())
                .onTapGesture { touched() }
                .highPriorityGesture(closeDrag)
                .frame(maxHeight: .infinity, alignment: .top)
                .ignoresSafeArea(edges: .top)
                .zIndex(1)
            VStack(spacing: 0) {
                // в тексте при простое шапка уходит вместе с кнопками — остаётся только текст
                // (просьба владельца 2026-11-21); первый тап возвращает всё, тап по шапке не перематывает строку
                Group {
                    // обе шапки — свои края и отступ сверху (PLAYER_D4 §2.2, §3.1)
                    if showLyrics { lyricsTopBar } else { topBar }
                }
                .highPriorityGesture(closeDrag)
                .opacity(chromeHidden ? 0 : 1)
                .offset(y: chromeHidden ? -16 : 0)
                .allowsHitTesting(!chromeHidden)
                .accessibilityHidden(chromeHidden)
                .disabled(chromeHidden)
                if showLyrics {
                    Spacer(minLength: 20)
                } else {
                    coverArea
                        .padding(.horizontal, Self.playerEdge)
                }
                // смена трека — без анимации (IOS_COMPACT Э5): новое название просто встаёт на место
                if let track = engine.current, !showLyrics {
                    // блок названия не сжимается: ужимается обложка «Обычный» / «Пластинка» (PLAYER_D4 §2.3)
                    HStack(spacing: 8) {
                        titleBlock(track)
                        if VisualBeta.enabled && style == .standard {
                            Spacer(minLength: 0)
                            likeButton.frame(width: 46, height: 46)
                                .background(Theme.text.opacity(0.09), in: Circle())
                        }
                    }
                        .padding(.horizontal, titleSideInset)
                        .layoutPriority(1)
                    // Часы позиции наблюдает только строка, а не вся обложка и управление.
                    PlayerLiveLyricPeek(track: track, lyricsStore: lyricsStore, sideInset: titleSideInset) {
                        Haptics.tap(); showLyrics = true
                    }
                    .layoutPriority(1)
                }
                Group {
                    if showLyrics, LyricPick.shared.on {
                        // выбор строк для карточки — вместо кнопок плеера
                        pickBar
                            .padding(.top, 20)
                            .padding(.horizontal, Self.playerEdge + belowInset)
                            .padding(.bottom, Self.playerBottom)
                            .transition(.opacity.combined(with: .move(edge: .bottom)))
                    } else {
                        bottomBlock
                            .transition(.opacity)
                    }
                }
                .animation(Motion.spring, value: LyricPick.shared.on)
                .opacity(chromeHidden ? 0 : 1)
                .offset(y: chromeHidden ? 24 : 0)
                .allowsHitTesting(!chromeHidden)
                .accessibilityHidden(chromeHidden)
                .disabled(chromeHidden)
            }
            .zIndex(2)
        }
    }

    // MARK: - Обложка: стили, жесты

    nonisolated private static let viewportSpace = "player-viewport"
    nonisolated private static let contentSpace = "player-content"
    /// Минимальный внутренний отступ колонки названия и строки текста от края обложки.
    private static let belowCoverInset: CGFloat = 10
    /// Поле плеера у обложки и колонки под ней; нижний блок и шапка его не используют.
    private static let playerEdge: CGFloat = 18
    /// Прежний отступ снизу — теперь только у панели выбора строк (`pickBar`).
    private static let playerBottom: CGFloat = 10

    /// Поле колонки под обложкой: тот же край, что у картинки (FIXES Э5б §1.3) — название, полоса, время и капсулы
    /// одной колонкой. Обложка ужата высотой экрана — колонка уже, но не уже кнопок (`PlayerControlsLayout`).
    private var belowInset: CGFloat {
        guard !showLyrics, playerSize.width > 0 else { return Self.belowCoverInset }
        let area = CGSize(width: playerSize.width - 36, height: max(0, playerSize.height - Self.belowCoverReserve))
        return CoverColumn.inset(area: area, style: style, minimum: Self.belowCoverInset,
                                 narrowest: PlayerControlsLayout.columnMinimumWidth)
    }
    /// Фон — картинка («Большой» или открытый текст): цвета макета (#f5f5f5, белый с прозрачностью). В «Обычном» и
    /// «Пластинке» на обложке фон — тема, там прежние `Theme.text` / `Theme.textSecondary`.
    private var onArt: Bool { showLyrics || style == .large }
    private var primaryColor: Color { onArt ? Color(PlayerMetrics.text) : Theme.text }
    private var secondaryColor: Color { onArt ? Color(PlayerMetrics.inactive) : Theme.textSecondary }
    /// Значки капсулы — светлые всегда: у капсулы своя тёмная заливка (PLAYER_D4 §2.1).
    private var capsuleIconColor: Color { VisualBeta.enabled && !onArt ? Theme.text : Color(PlayerMetrics.inactive) }
    private var capsuleAccent: Color { Color(PlayerSurfacePalette.artAccent(ThemeStore.shared.tokens)) }

    /// Название и исполнитель выровнены по обложке с минимальным отступом.
    private var titleSideInset: CGFloat {
        let minimum = PlayerMetrics.Title.sideInset
        guard style != .large else { return minimum }
        return max(minimum, Self.playerEdge + belowInset)
    }

    /// Сколько по высоте занимает всё, кроме обложки (шапка, название, строка текста, полоса, кнопки) — оценка с запасом
    /// вниз: на больших iPhone обложка упирается в ширину, и поле = край картинки; на маленьких колонка чуть уже.
    private static let belowCoverReserve: CGFloat = 340

    /// Градусов в секунду: оборот за 24 с — спокойно, как на ПК (`Player.svelte` `vinyl-spin`).
    private static let spinSpeed = 15.0

    private func onCover(_ point: CGPoint) -> Bool {
        coverFrame.insetBy(dx: -8, dy: -8).contains(point)
    }

    // MARK: - Смена трека свайпом по обложке

    /// Смена обложки свайпом: старая уходит на шестую часть ширины экрана в сторону свайпа и гаснет, новая приходит с
    /// другой стороны на столько же и проявляется; между ними на краю виден чёрный фон (как на скрине владельца 2026-12-15).
    private static let flipDuration = 0.3
    private static let flipShare: CGFloat = 1.0 / 6

    private struct FlipStep: ViewModifier {
        var x: CGFloat
        var opacity: Double
        func body(content: Content) -> some View { content.offset(x: x).opacity(opacity) }
    }

    /// Переход обложки: ширина сдвига — шестая часть ширины; «Меньше движения» — только затухание.
    private func flip(width: CGFloat) -> AnyTransition {
        let shift = reduceMotion ? 0 : width * Self.flipShare
        return .asymmetric(
            insertion: .modifier(active: FlipStep(x: -flipDir * shift, opacity: 0), identity: FlipStep(x: 0, opacity: 1)),
            removal: .modifier(active: FlipStep(x: flipDir * shift, opacity: 0), identity: FlipStep(x: 0, opacity: 1)))
    }

    /// Текущая обложка. Смена трека внутри `withAnimation` — прежняя уходит, новая приходит (`id` по ref); соседей нет
    /// и обложка за пальцем не едет (решение владельца 2026-12-15, прежняя карусель убрана).
    private func coverPage<Page: View>(@ViewBuilder _ page: @escaping (String?) -> Page) -> some View {
        ZStack {
            page(engine.current?.coverURL)
                .id(engine.current?.ref)
                .transition(flip(width: playerSize.width))
        }
    }

    /// Отпустили палец на обложке. Засчитано и есть сосед — трек меняется сразу (звук не ждёт), обложка и фон коротко
    /// сдвигаются и гаснут в новые; засчитан лайк — лайк; не засчитано — ничего.
    private func coverReleased(dx: Double, predicted: Double) {
        let direction = CoverSwipe.direction(dx: dx, predicted: predicted, width: coverFrame.width)
        let action = direction.map { Gestures.action(settings, .player, $0) } ?? .off
        if let direction, action == .next || action == .previous, engine.neighbor(for: action) != nil {
            flipDir = direction == .left ? -1 : 1
            withAnimation(.easeOut(duration: Self.flipDuration)) {
                Haptics.trackStep(at: engine.pos) { engine.swipe(to: action) }
            }
            return
        }
        if direction != nil, action == .like { GestureRunner.perform(action, track: engine.current) }
    }

    /// Квадратная обложка либо вращающаяся пластинка.
    private var coverArea: some View {
        styledCover
        .scaleEffect(tapSqueeze ? CoverTapFeedback.scale : 1)
        .contentShape(Rectangle())
        .gesture(CoverTapGesture(playback: { coverPlaybackKey }, begin: beginCoverTap,
                                 release: coverTap, cancel: cancelCoverTaps))
        .accessibilityElement(children: .ignore)
        .accessibilityHidden(coverPlaybackKey == nil)
        .accessibilityLabel(t(engine.transportPlaying ? "Пауза" : "Играть"))
        .accessibilityValue(engine.current?.title ?? "")
        .accessibilityAddTraits(.isButton)
        .accessibilityAction {
            guard coverPlaybackKey != nil else { return }
            coverToggle()
        }
        .overlay { likeBurstView.accessibilityHidden(true) }
        .onGeometryChange(for: CGRect.self) { $0.frame(in: .named(Self.contentSpace)) } action: { coverFrame = $0 }
    }

    private var styledCover: some View {
        Group {
            switch style {
            case .large:
                Color.clear
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
            case .standard:
                // смена трека кнопкой — без «отскока» и затухания (IOS_COMPACT Э5); свайпом — затухание
                coverPage { url in
                    CoverImage(url: url, cornerRadius: 22)
                        .aspectRatio(1, contentMode: .fit)
                        .coverDestination(.player, ref: engine.current?.ref, radius: 22)
                        .shadow(color: .black.opacity(0.45), radius: 24, y: 12)
                        .padding(.horizontal, 10)
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            case .vinyl:
                vinyl
                    .padding(.horizontal, 6)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
            }
        }
        .padding(.vertical, style == .large ? 0 : 18)
    }

    /// «Пластинка»: просто круглая обложка во всю площадь, медленно вращается, пока играет — без диска,
    /// бороздок и иглы (владелец 2026-11-22: «не в буквальном смысле»; как на ПК).
    private var vinyl: some View {
        TimelineView(.animation(minimumInterval: 1 / 60, paused: scenePhase != .active || !engine.isPlaying || reduceMotion)) { context in
            let angle = spinBase + (spinStart.map { context.date.timeIntervalSince($0) } ?? 0) * Self.spinSpeed
            GeometryReader { proxy in
                let side = min(proxy.size.width, proxy.size.height)
                // новая обложка вращается с тем же углом — при смене трека пластинка не дёргается
                coverPage { url in
                    CoverImage(url: url, cornerRadius: side / 2)
                        .frame(width: side, height: side)
                        .clipShape(Circle())
                        .rotationEffect(.degrees(angle))
                        .coverDestination(.player, ref: engine.current?.ref, radius: side / 2)
                        .shadow(color: .black.opacity(0.45), radius: 24, y: 12)
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            }
            .aspectRatio(1, contentMode: .fit)
        }
    }

    private struct CoverTapBindings: Equatable {
        let double: GestureAction
        let triple: GestureAction
    }

    private var coverPlaybackKey: CoverPlaybackPress.Key? {
        guard router.playerOpen, !showLyrics, !RemoteControl.shared.isActive, let ref = engine.current?.ref else { return nil }
        return .init(ref: ref, generation: engine.timelineGeneration)
    }

    private var coverTapBindings: CoverTapBindings {
        .init(double: Gestures.action(settings, .double_tap), triple: Gestures.action(settings, .triple_tap))
    }

    private func beginCoverTap() {
        transit?.cancel()
        // Не даем таймеру предыдущего тапа сработать во время новой попытки свайпа или удержания.
        coverTapTask?.cancel()
        coverTapTask = nil
        coverTapSequence.begin(at: ContinuousClock.now)
    }

    private func coverTap(_ key: CoverPlaybackPress.Key) {
        guard coverPlaybackKey == key else { cancelCoverTaps(); return }
        let bindings = coverTapBindings
        let update = coverTapSequence.release(at: ContinuousClock.now, double: bindings.double != .off, triple: bindings.triple != .off)
        if case let .wait(deadline) = update {
            // Таймер нужен только для явно настроенного двойного/тройного тапа.
            if coverTapTask == nil {
                coverTapTask = Task { @MainActor in
                    do { try await Task.sleep(until: deadline, clock: .continuous) } catch { return }
                    coverTapTask = nil
                    guard coverPlaybackKey == key, coverTapBindings == bindings else { cancelCoverTaps(); return }
                    let update = coverTapSequence.expire(at: deadline, double: bindings.double != .off,
                                                        triple: bindings.triple != .off)
                    finishCoverTap(update, bindings: bindings)
                }
            }
        } else {
            finishCoverTap(update, bindings: bindings)
        }
    }

    private func finishCoverTap(_ update: CoverTapSequence.Update, bindings: CoverTapBindings) {
        guard case let .perform(result) = update else { return }
        switch result {
        case .toggle: coverToggle()
        case .double, .triple:
            cancelCoverTaps()
            coverTapped(result == .double ? bindings.double : bindings.triple)
        }
    }

    private func cancelCoverTaps() {
        coverTapTask?.cancel()
        coverTapTask = nil
        coverTapSequence.cancel()
    }

    /// Тап по обложке: пауза / играть и короткая отдача — сжатие и возврат (≈150 мс); «Меньше движения» — без сжатия.
    private func coverToggle() {
        guard engine.current != nil else { return }
        togglePlayback()
        guard !reduceMotion else { return }
        withAnimation(.easeOut(duration: CoverTapFeedback.pressDuration)) { tapSqueeze = true }
        Task {
            try? await Task.sleep(for: .seconds(CoverTapFeedback.pressDuration))
            withAnimation(.easeOut(duration: CoverTapFeedback.releaseDuration)) { tapSqueeze = false }
        }
    }

    private func togglePlayback() {
        cancelCoverTaps()
        engine.toggle()
    }

    private func coverTapped(_ action: GestureAction) {
        guard action != .off, let track = engine.current else { return }
        if action == .like {
            // двойной тап ставит лайк (не снимает) — как в соцсетях; сердце вспыхивает
            if !library.isLiked(track) { library.toggleLike(track) }
            Haptics.hold()
            likeBurst += 1
            return
        }
        GestureRunner.perform(action, track: track)
    }

    private var likeBurstView: some View {
        SonarIcon(.heart, filled: true, size: 110)
            .foregroundStyle(Theme.accent)
            .shadow(color: .black.opacity(0.35), radius: 18)
            .scaleEffect(burstShown ? 1 : 0.4)
            .opacity(burstShown ? 1 : 0)
            .allowsHitTesting(false)
            .onChange(of: likeBurst) {
                withAnimation(.spring(response: 0.3, dampingFraction: 0.55)) { burstShown = true }
                Task {
                    try? await Task.sleep(for: .milliseconds(650))
                    withAnimation(.easeOut(duration: 0.3)) { burstShown = false }
                }
            }
    }

    /// Фон «Обычного» и «Пластинки» (`player.background`): без фона, размытая обложка или цвет обложки.
    private var backdrop: some View {
        GeometryReader { proxy in
            ZStack {
                Theme.background
                switch PlayerBackground.current(settings) {
                case .none:
                    EmptyView()
                case .cover_blur:
                    CoverImage(url: engine.current?.coverURL, cornerRadius: 0, blurredBackdrop: true)
                        .frame(width: proxy.size.width * 1.5, height: proxy.size.height * 1.2)
                        .blur(radius: 60)
                        .saturation(1.2)
                        .opacity(0.7)
                        .id(engine.current?.ref)
                        .transition(.opacity)
                    LinearGradient(colors: [.black.opacity(0.2), .black.opacity(0.45), .black.opacity(0.8)],
                                   startPoint: .top, endPoint: .bottom)
                case .cover_color:
                    LinearGradient(colors: [Theme.tint.opacity(0.9), Theme.glow.opacity(0.35), Theme.background],
                                   startPoint: .top, endPoint: .bottom)
                }
            }
            .frame(width: proxy.size.width, height: proxy.size.height)
            .clipped()
        }
        .ignoresSafeArea()
        .animation(.easeInOut(duration: 0.6), value: engine.current?.ref)
        .animation(.easeInOut(duration: 0.4), value: PlayerBackground.current(settings))
    }

    // MARK: - Текст песни

    /// Фон текста: обложка, сильно размытая и затемнённая, — цветные пятна, как на скринах.
    private var lyricsBackground: some View {
        GeometryReader { proxy in
            ZStack {
                Color.black
                CoverImage(url: engine.current?.coverURL, cornerRadius: 0, blurredBackdrop: true)
                    .frame(width: proxy.size.width * 1.6, height: proxy.size.height * 1.2)
                    .blur(radius: 70)
                    .saturation(1.3)
                    .opacity(0.85)
                    .id(engine.current?.ref)
                    .transition(.opacity)
                LinearGradient(colors: [.black.opacity(0.15), .black.opacity(0.35), .black.opacity(0.7)],
                               startPoint: .top, endPoint: .bottom)
            }
            .frame(width: proxy.size.width, height: proxy.size.height)
            .clipped()
        }
        .ignoresSafeArea()
        .animation(.easeInOut(duration: 0.8), value: engine.current?.ref)
    }

    @ViewBuilder
    private var lyricsLayer: some View {
        if let track = engine.current {
            Group {
                if let lyrics = lyricsStore.lyrics, lyricsStore.trackRef == track.ref, !lyrics.lines.isEmpty {
                    LyricsView(
                        lyrics: lyrics,
                        offset: lyricsStore.offset(for: track.ref),
                        look: LyricsLook.current(),
                        translation: lyricsStore.translation,
                        tools: $readingTools,
                        // слой начинается у верхней и кончается у нижней безопасной зоны (PLAYER_D4 §3.2)
                        topInset: PlayerMetrics.LyricsField.topInset,
                        bottomInset: lyricsPlaybackBottomInset,
                        onSeek: { engine.userSeek(to: $0) },
                        onTouch: touched
                    )
                    .id(track.ref)
                } else if lyricsStore.trackRef != track.ref || lyricsStore.loading {
                    ProgressView().tint(.white).frame(maxWidth: .infinity, maxHeight: .infinity)
                } else {
                    VStack(spacing: 12) {
                        SonarIcon(.lyrics, size: 34).foregroundStyle(Color.white.opacity(0.6))
                        Text(lyricsStore.failed ?? "Текст не найден")
                            .font(.system(size: 17, weight: .medium))
                            .foregroundStyle(Color.white.opacity(0.75))
                        Button("Найти заново") { Task { await lyricsStore.reload(for: track) } }
                            .font(.system(size: 15, weight: .semibold))
                            .foregroundStyle(Theme.accent)
                    }
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                }
            }
            // строки, ушедшие под шапку, гаснут — шапка читается и не спорит с текстом; внизу тоже гаснут, иначе слой
            // (он кончается у нижней безопасной зоны) резал бы строку по прямой линии (просьба владельца 2026-12-15)
            .mask {
                VStack(spacing: 0) {
                    LinearGradient(stops: [.init(color: .clear, location: 0), .init(color: .clear, location: 0.35),
                                           .init(color: .black, location: 1)],
                                   startPoint: .top, endPoint: .bottom)
                        .frame(height: Self.lyricsFade)
                    Color.black
                    // кнопки видны: затухание 56 кончается ровно на нижнем краю поля (y = 624), ниже — прозрачно
                    // (макет `D4-Text.html`); спрятаны — как раньше, затухание 90 у края слоя
                    LinearGradient(colors: [.black, .clear], startPoint: .top, endPoint: .bottom)
                        .frame(height: chromeHidden ? Self.lyricsFadeBottom : PlayerMetrics.LyricsField.bottomFade)
                    Color.clear
                        .frame(height: chromeHidden ? 0 : lyricsPlaybackBottomInset)
                }
                .animation(Motion.spring, value: chromeHidden)
            }
            .contentShape(Rectangle())
            .onTapGesture { touched() }
            .onLongPressGesture(minimumDuration: 0.45) {
                guard !LyricPick.shared.on else { return }
                Haptics.hold()
                openLyricsMenu()
            }
        }
    }

    private var lyricsPlaybackBottomInset: CGFloat {
        let base = PlayerMetrics.LyricsField.layerBottomInset(
            chromeHidden: chromeHidden, waveSlider: SliderStyle.current(settings) == .wave_bars, safeBottom: safeBottom)
        return chromeHidden ? base : base + PlayerFooterGeometry.bottomGrowth(
            height: timeRowHeight, baseHeight: PlayerMetrics.Bottom.timeRowHeight,
            baseGap: PlayerMetrics.Bottom.timeToBar, hasNext: footerTrack != nil)
    }

    /// Высота затухания текста под шапкой (шапка — 52 pt).
    private static let lyricsFade: CGFloat = 110

    /// Высота затухания текста у нижнего края слоя, когда кнопки спрятаны (с кнопками — `LyricsField.bottomFade`): перекрывает нижнюю безопасную зону (≈ 34 pt), чтобы строка не рубилась.
    private static let lyricsFadeBottom: CGFloat = 90

    /// Шапка в тексте (PLAYER_D4 §3.1): «⌄» слева нет (закрывает смахивание по верхней полосе); капсула с треком ровно по
    /// центру экрана (тап — обратно к обложке), ⋮ у правого края, их центры по высоте совпадают. Верх капсулы на 9 pt
    /// ниже верхней безопасной зоны.
    private var lyricsTopBar: some View {
        let m = PlayerMetrics.LyricsHeader.self
        let more = PlayerMetrics.CoverHeader.self
        return ZStack {
            lyricsHeaderCapsule
            HStack(spacing: 0) {
                if lyricsStore.trackRef == engine.current?.ref, lyricsStore.lyrics?.lines.isEmpty == false, !LyricPick.shared.on {
                    CircleButton(icon: readingTools ? .close : .search, size: 44,
                                 label: readingTools ? t("Закрыть") : t("Найти в тексте")) {
                        touched()
                        readingTools.toggle()
                    }
                    .padding(.leading, more.moreEdge)
                }
                Spacer(minLength: 0)
                // ⋮ — то же меню трека, что и без текста; меню текста (там же перевод) — зажать текст или кнопку текста
                Button {
                    touched()
                    if let track = engine.current { present(.track(TrackMenuItem(track: track)), from: .track) }
                } label: {
                    SonarIcon(.more, size: more.moreIcon)
                        .foregroundStyle(Color(more.foreground))
                        .frame(width: more.moreFrame, height: more.moreFrame)
                        .overlay(alignment: .topTrailing) { downloadMark(engine.current?.ref) }
                        .contentShape(Rectangle())
                }
                .buttonStyle(PressableStyle(scale: PlayerControlsLayout.pressedScale))
                .padding(.trailing, more.moreEdge)
                .accessibilityLabel(menuLabel(engine.current?.ref))
                .accessibilityFocused($entryFocus, equals: .track)
            }
        }
        .padding(.top, m.topOffset)
        // промежутки шапки тоже шапка: тап — показать кнопки, а не перемотать строку под ней
        .contentShape(Rectangle())
        .onTapGesture { touched() }
    }

    /// Капсула шапки текста: круглая обложка 40 · название и исполнитель. Ширина по содержимому, не больше экрана
    /// минус 56 с каждой стороны; дальше многоточие.
    private var lyricsHeaderCapsule: some View {
        let m = PlayerMetrics.LyricsHeader.self
        return Button { showLyrics = false } label: {
            CappedWidth(limit: PlayerMetrics.headerCapsuleMaxWidth(screenWidth: playerSize.width)) {
                HStack(spacing: m.gap) {
                    // капсула высотой 52 с полями 6: круг 40 идёт по её дуге
                    CoverImage(url: engine.current?.coverURL, cornerRadius: m.cover / 2)
                        .frame(width: m.cover, height: m.cover)
                        .layoutPriority(1)
                    VStack(alignment: .leading, spacing: 0) {
                        Text(engine.current.map { ReuploadStore.shared.title(for: $0) } ?? "")
                            .font(.system(size: m.titleFont, weight: .semibold))
                            .foregroundStyle(Color(m.titleColor))
                            .lineLimit(1)
                            .truncationMode(.tail)
                            .frame(height: m.titleLine)
                        (engine.current.map { ReuploadStore.shared.artistText(for: $0) } ?? Text(""))
                            .font(.system(size: m.artistFont))
                            .foregroundStyle(Color(m.artistColor))
                            .lineLimit(1)
                            .truncationMode(.tail)
                            .frame(height: m.artistLine)
                    }
                }
                .padding(.leading, m.leading)
                .padding(.trailing, m.trailing)
            }
            .frame(height: m.height)
            .background { PlayerSurfaceFill(shape: Capsule(), role: .lyrics) }
        }
        .buttonStyle(PressableStyle())
        .accessibilityLabel(t("Вернуться к обложке"))
    }

    /// Касание экрана — кнопки возвращаются, отсчёт простоя сначала.
    private func touched() {
        lastTouch = Date()
        if chromeHidden { chromeHidden = false }
    }

    private var idleDeadline: Date? {
        guard scenePhase == .active, showLyrics, !readingTools, !chromeHidden, engine.isPlaying,
              !voiceOver, !dialogs.busy, dragDown == 0, !scrubbing.active, !LyricPick.shared.on else { return nil }
        return lastTouch.addingTimeInterval(2.5)
    }

    // MARK: - Карточка строк

    /// Из меню текста: меню закрывается, кнопки возвращаются, тап по строке теперь её отмечает.
    private func startPick() {
        guard let track = engine.current, lyricsStore.trackRef == track.ref,
              let lyrics = lyricsStore.lyrics, lyrics.lines.contains(where: LyricPick.eligible) else { return }
        cardPickLyrics = lyrics
        cardPickOwner = ListeningSession.current
        cardPickGeneration = engine.timelineGeneration
        showLyrics = true
        readingTools = false
        chromeHidden = false
        lastTouch = Date()
        LyricPick.shared.start()
    }

    private func makeCard() {
        guard LyricPick.shared.on, showLyrics, let track = engine.current, let lyrics = lyricsStore.lyrics,
              lyricsStore.trackRef == track.ref, lyrics == cardPickLyrics,
              ListeningSession.current == cardPickOwner, engine.timelineGeneration == cardPickGeneration else {
            LyricPick.shared.cancel()
            return
        }
        let lines = LyricPick.shared.texts(in: lyrics.lines)
        guard !lines.isEmpty else { return }
        LyricPick.shared.cancel()
        present(.card(LyricCardRequest(lines: lines, track: track, owner: ListeningSession.current,
                                       generation: engine.timelineGeneration, lyrics: lyrics)), from: .lyrics)
    }

    /// Низ плеера в выборе строк: сколько выбрано, «Отмена» и «Сделать карточку».
    private var pickBar: some View {
        let count = LyricPick.shared.picked.count
        return VStack(spacing: Sp.s3) {
            Text(count == 0
                 ? t("Выбери до четырёх строк, и получится картинка, как у Genius")
                 : t("Выбрано {n} из {max}", ["n": String(count), "max": String(LyricCardLayout.maxLines)]))
                .font(.system(size: 15, weight: .medium))
                .foregroundStyle(Color.white.opacity(0.75))
                .multilineTextAlignment(.center)
                .contentTransition(.numericText())
                .animation(Motion.spring, value: count)
            HStack(spacing: Sp.s2) {
                Button {
                    LyricPick.shared.cancel()
                } label: {
                    Text(t("Отмена"))
                        .font(.system(size: 16, weight: .semibold))
                        .foregroundStyle(Color.white)
                        .frame(maxWidth: .infinity)
                        .frame(height: 52)
                        .background(Color.white.opacity(0.14), in: Capsule())
                        .contentShape(Capsule())
                }
                .buttonStyle(PressableStyle(scale: 0.97))
                Button(action: makeCard) {
                    Text(t("Сделать карточку"))
                        .font(.system(size: 16, weight: .semibold))
                        .foregroundStyle(Color.black)
                        .frame(maxWidth: .infinity)
                        .frame(height: 52)
                        .background(Color.white, in: Capsule())
                        .contentShape(Capsule())
                }
                .buttonStyle(PressableStyle(scale: 0.97))
                .disabled(count == 0)
                .opacity(count == 0 ? 0.45 : 1)
                .animation(Motion.spring, value: count == 0)
            }
        }
        .padding(.bottom, Sp.s4)
    }

    /// Высота полосы сверху, за которую плеер смахивается вниз.
    private static let closeZone: CGFloat = 150

    /// Смахнуть вниз за верх экрана — свернуть плеер.
    private var closeDrag: some Gesture {
        DragGesture(minimumDistance: 12, coordinateSpace: .global)
            .updating($headerDragging) { _, state, _ in state = true }
            .onChanged { value in
                let dx = value.translation.width, dy = value.translation.height
                swipeIntent.begin(x: value.startLocation.x, dx: dx, dy: dy, horizontal: false, vertical: true)
                dragDown = swipeIntent == .sheet ? max(0, dy) : 0
            }
            .onEnded { value in
                let dy = value.translation.height
                defer { swipeIntent = .undecided }
                if swipeIntent == .sheet, dy > abs(value.translation.width) * 1.2,
                   dy > 120 || value.predictedEndTranslation.height > 320 {
                    close()
                    return
                }
                settlePlayer()
                touched()
            }
    }

    /// Обложка на весь экран, к низу — в чёрный.
    /// Вид «Большой»: обложка на весь экран. Чуть выше названия (`largeBlurStart` — доля высоты) под ней проявляется её же
    /// размытая копия и затемнение, к низу — сильнее (просьба владельца 2026-12-13: «на весь экран, а снизу размытие
    /// примерно на 50%»; 2026-12-15: на светлой обложке текст не виден — «затемняй и блюрь немного»).
    private var background: some View {
        GeometryReader { proxy in
            let cover = CoverImage(url: engine.current?.coverURL, cornerRadius: 0)
                .frame(width: proxy.size.width, height: proxy.size.height)
                // фон «Большой» и есть обложка: смена трека кнопкой — сразу (Э5), свайпом по обложке — затухание
                .id(engine.current?.ref)
                .transition(flip(width: proxy.size.width))
            ZStack {
                Color.black
                // В большом виде обложка уже заполняет фон. Показываем весь плеер одним слоем.
                cover
                cover
                    .blur(radius: Self.largeBlurRadius)
                    // край размытия не должен светлеть прозрачной каймой
                    .scaleEffect(1.06)
                    .mask(
                        LinearGradient(
                            stops: [.init(color: .clear, location: Self.largeBlurStart),
                                    .init(color: .black.opacity(Self.largeBlurMid), location: Self.largeMidAt),
                                    .init(color: .black.opacity(Self.largeBlurBottom), location: 1)],
                            startPoint: .top, endPoint: .bottom)
                    )
                // затемнение начинается выше названия: на светлой обложке белый текст иначе тонет (просьба владельца 2026-12-15)
                LinearGradient(
                    stops: [.init(color: .clear, location: Self.largeBlurStart),
                            .init(color: .black.opacity(Self.largeShadeMid), location: Self.largeMidAt),
                            .init(color: .black.opacity(Self.largeShade), location: 1)],
                    startPoint: .top, endPoint: .bottom)
                // верхнее затемнение под шапкой (макет, PLAYER_D4 §2.4): от самого верха экрана, высота 170;
                // `background` только у «Большого» — в тексте его нет
                LinearGradient(
                    colors: [Color(PlayerMetrics.CoverHeader.topScrimColor),
                             Color(PlayerMetrics.CoverHeader.topScrimColor).opacity(0)],
                    startPoint: .top, endPoint: .bottom)
                    .frame(height: PlayerMetrics.CoverHeader.topScrimHeight)
                    .frame(maxHeight: .infinity, alignment: .top)
            }
            .frame(width: proxy.size.width, height: proxy.size.height)
            .clipped()
        }
        .ignoresSafeArea()
    }

    /// С какой доли высоты экрана начинается размытие и затемнение (чуть выше названия), где лежит средняя точка (`largeMidAt` —
    /// название и строка текста), сила размытия и затемнения в ней и внизу (0…1), радиус размытия.
    private static let largeBlurStart: CGFloat = 0.40
    private static let largeMidAt: CGFloat = 0.58
    private static let largeBlurMid: Double = 0.6
    private static let largeBlurBottom: Double = 0.95
    private static let largeBlurRadius: CGFloat = 28
    private static let largeShadeMid: Double = 0.65
    private static let largeShade: Double = 0.9

    /// Шапка обложки (PLAYER_D4 §2.2): ⌄ у левого края, ⋮ у правого, капсула контекста ровно по центру экрана (не между
    /// кнопками) и не шире экрана минус 56 с каждой стороны. Верх шапки на 11 pt ниже верхней безопасной зоны.
    private var topBar: some View {
        let m = PlayerMetrics.CoverHeader.self
        return ZStack {
            if VisualBeta.enabled && style == .standard {
                Button { openQueue() } label: {
                    Text(engine.contextLabel.isEmpty ? t("Очередь") : engine.contextLabel)
                        .font(.headline).foregroundStyle(primaryColor).lineLimit(1)
                        .frame(maxWidth: PlayerMetrics.headerCapsuleMaxWidth(screenWidth: playerSize.width), minHeight: 44)
                        .contentShape(Rectangle())
                }
                .buttonStyle(PressableStyle())
                .accessibilityLabel(t("Очередь"))
                .accessibilityValue(engine.contextLabel)
                .accessibilityFocused($entryFocus, equals: .queue)
            } else {
                contextCapsule
            }
            HStack(spacing: 0) {
                Button { close() } label: {
                    SonarIcon(.chevronDown, size: m.backIcon)
                        .foregroundStyle(primaryColor)
                        .frame(width: m.backFrame, height: m.backFrame)
                        // без формы кнопка ловит тап только по линиям стрелки, а мимо — полоса «смахнуть вниз» под шапкой
                        .contentShape(Rectangle())
                }
                .buttonStyle(PressableStyle(scale: PlayerControlsLayout.pressedScale))
                .accessibilityLabel(t("Свернуть"))
                .padding(.leading, m.backEdge)
                Spacer(minLength: 0)
                Button {
                    if let track = engine.current { present(.track(TrackMenuItem(track: track)), from: .track) }
                } label: {
                    SonarIcon(VisualBeta.enabled ? .moreH : .more, size: m.moreIcon)
                        .foregroundStyle(primaryColor)
                        .frame(width: m.moreFrame, height: m.moreFrame)
                        .overlay(alignment: .topTrailing) { downloadMark(engine.current?.ref) }
                        .contentShape(Rectangle())
                }
                .buttonStyle(PressableStyle(scale: PlayerControlsLayout.pressedScale))
                .padding(.trailing, m.moreEdge)
                .disabled(engine.current == nil)
                .accessibilityLabel(menuLabel(engine.current?.ref))
                .accessibilityFocused($entryFocus, equals: .track)
            }
        }
        .padding(.top, m.topOffset)
    }

    /// Капсула контекста: значок · название («Любимые», «Sonar Mix», плейлист…) · при перемешивании белый круг. Без «⌄».
    /// Ширина по содержимому, не больше экрана минус 56 с каждой стороны; тап — очередь.
    private var contextCapsule: some View {
        let m = PlayerMetrics.CoverHeader.self
        let context = engine.contextLabel
        let queue = t("Очередь")
        // На большой обложке действие видно до потенциального усечения источника.
        let title = style == .large && context != queue ? "\(queue) · \(context)" : context
        return Button { openQueue() } label: {
            CappedWidth(limit: PlayerMetrics.headerCapsuleMaxWidth(screenWidth: playerSize.width)) {
                HStack(spacing: m.contextGap) {
                    SonarIcon(PlayerContextIcon.of(context: engine.contextTitle, isWave: engine.isWave), filled: true,
                              size: m.contextIcon)
                    Text(verbatim: title)
                        .font(.system(size: m.contextFont, weight: .semibold))
                        .lineLimit(1)
                        .truncationMode(.tail)
                    if engine.shuffle {
                        SonarIcon(.shuffle, size: m.shuffleIcon)
                            .foregroundStyle(Color(m.shuffleIconColor))
                            .frame(width: m.shuffleCircle, height: m.shuffleCircle)
                            .background(Color(m.shuffleCircleFill), in: Circle())
                            .transition(.scale.combined(with: .opacity))
                    }
                }
                .padding(.leading, m.contextLeading)
                .padding(.trailing, m.contextTrailing)
            }
            .foregroundStyle(Color(m.foreground))
            .frame(height: m.contextHeight)
            .background { PlayerSurfaceFill(shape: Capsule(), role: .context) }
        }
        .buttonStyle(PressableStyle())
        .animation(Motion.spring, value: engine.shuffle)
        .accessibilityLabel(t("Очередь"))
        .accessibilityValue(context)
        .accessibilityFocused($entryFocus, equals: .queue)
    }

    private func openQueue(from source: PlayerDialogs.Source = .queue) {
        if sidebarWidth > 0 {
            guard swipeIntent.canPresentPlayerSheet(dragging: dragging || headerDragging, presenting: dialogs.busy) else { return }
            cancelCoverTaps()
            touched()
            if !queuePanel.showingShelf { queuePanel.requestedFocus = .current }
        } else {
            present(.queue, from: source)
        }
    }

    /// Тени текста названия и исполнителя (PLAYER_D4 §2.3): `0 1 3 rgba(0,0,0,.4)` и `0 1 16 rgba(0,0,0,.5)`.
    /// Только когда текст лежит на картинке (`onArt`); без картинки под текстом теней нет.
    @ViewBuilder
    private func titleShadowed<Content: View>(_ content: Content) -> some View {
        let m = PlayerMetrics.Title.self
        if onArt {
            content
                .shadow(color: .black.opacity(m.shadow1Alpha), radius: m.shadow1Radius, x: 0, y: m.shadow1Y)
                .shadow(color: .black.opacity(m.shadow2Alpha), radius: m.shadow2Radius, x: 0, y: m.shadow2Y)
        } else {
            content
        }
    }

    private func titleBlock(_ track: Track) -> some View {
        let align = TitleAlign.current(settings)
        let horizontal: HorizontalAlignment = align == .left ? .leading : align == .right ? .trailing : .center
        let frameAlign: Alignment = align == .left ? .leading : align == .right ? .trailing : .center
        let text: TextAlignment = align == .left ? .leading : align == .right ? .trailing : .center
        // название и артист без кнопок рядом (PACK_3 §3): ♥ — в капсуле «трек» под транспортом; выравнивание — `TitleAlign`
        let m = PlayerMetrics.Title.self
        return VStack(alignment: horizontal, spacing: Sp.s1) {
            // С открытым текстом песни блока нет — там своя строка трека
            VStack(alignment: horizontal, spacing: largeType ? 0 : m.titleToArtist) {
                titleShadowed(
                    PlayerTrackTitle(title: ReuploadStore.shared.title(for: track), align: text,
                                     color: primaryColor, largeType: largeType || (VisualBeta.enabled && dynamicType.isAccessibilitySize),
                                     compact: playerSize.height < 640 || playerSize.width < 360))
                artistLink(track)
            }
            // трек Spotify играет из другого сервиса: мелкая подпись «играет с SoundCloud», пока источник не найден — нет
            // у резерва сервис уже назван в плашке качества — тут подпись только у Spotify, без повтора
            if ServiceRegistry.service(of: track.ref) == .sp, let from = engine.playsFrom(for: track) {
                Text(from)
                    .font(.system(size: 13, weight: .medium))
                    .foregroundStyle(Theme.textTertiary)
                    .lineLimit(1)
                    .transition(.opacity)
            }
            // «Почему этот трек» — у треков волны, одной строкой
            if let reason = engine.waveReason(for: track) {
                HStack(spacing: 5) {
                    SonarIcon(.info, size: 13)
                    Text(reason)
                        .lineLimit(1)
                        .truncationMode(.tail)
                }
                .font(.system(size: 13, weight: .medium))
                .foregroundStyle(Theme.textSecondary)
                .transition(.opacity.combined(with: .offset(y: 4)))
                .accessibilityLabel("Почему этот трек: \(reason)")
            }
            if let parts = engine.ownSoundParts {
                OwnSoundChip(parts: parts) { present(.speed, from: .chip) }
                    .accessibilityFocused($entryFocus, equals: .chip)
            }
        }
        .frame(maxWidth: .infinity, alignment: frameAlign)
        .animation(Motion.spring, value: engine.servedBy)
        .animation(Motion.spring, value: engine.ownSoundParts)
        .animation(Motion.spring, value: align)
    }

    /// Исполнитель — тап открывает его страницу (плеер уезжает вниз); несколько — список на выбор.
    /// Долгое нажатие — «Скопировать».
    @ViewBuilder
    private func artistLink(_ track: Track) -> some View {
        let label = HStack(spacing: 6) {
            // у перезалива аватар — залившего, не артиста: без него
            if settings.bool("player.artist_avatars"), ReuploadStore.shared.view(for: track) == nil,
               let avatar = track.artists.first?.avatarURL {
                CoverImage(url: avatar, cornerRadius: 10)
                    .frame(width: 20, height: 20)
            }
            titleShadowed(
                ReuploadStore.shared.artistText(for: track)
                    .font(largeType || (VisualBeta.enabled && style == .standard) ? .body.weight(.medium) : .system(size: PlayerMetrics.Title.artistFont))
                    .foregroundStyle(onArt ? Color(PlayerMetrics.Title.artistColor) : Theme.textSecondary)
                    .lineLimit(VisualBeta.enabled && dynamicType.isAccessibilitySize ? 2 : 1)
                    .truncationMode(.tail))
        }
        // Размер цели касания не зависит от наличия аватара.
        .frame(minHeight: largeType ? Ctl.l : PlayerMetrics.Title.artistLine)
        .contentShape(Rectangle())
        Group {
            if track.artists.filter({ !$0.ref.isEmpty }).count > 1 {
                Menu {
                    ForEach(track.artists.filter { !$0.ref.isEmpty }, id: \.self) { artist in
                        Button(artist.name) { openArtist(artist) }
                    }
                } label: { label }
            } else if let artist = track.artists.first(where: { !$0.ref.isEmpty }) {
                Button { openArtist(artist) } label: { label }
                    .buttonStyle(PressableStyle())
            } else {
                label
            }
        }
        .contextMenu {
            Button { UIPasteboard.general.string = track.artist } label: { Text("Скопировать") }
        }
        .accessibilityLabel("Исполнитель: \(track.artist)")
    }

    private func openArtist(_ artist: ArtistRef) {
        router.push(.artist(ref: artist.ref, name: artist.name), on: chrome.tab, chrome: chrome)
    }

    private func settlePlayer() {
        guard dragDown != 0 else { return }
        let motion: Animation? = reduceMotion || !settings.bool(LookKey.animations) ? nil : .easeOut(duration: 0.2)
        withAnimation(motion) { dragDown = 0 }
    }

    private func close() {
        cancelCoverTaps()
        router.playerOpen = false
    }


    private var footerTrack: Track? {
        settings.bool("queue.preview") ? engine.nextTrackPreview : nil
    }

    private func timeRow(next: Track?) -> some View {
        PlayerTimeRowLayout {
            PlayerTimelinePositionText(scrubbing: scrubbing)
                .fixedSize(horizontal: true, vertical: false)
            Text(Self.time(engine.duration)).fixedSize(horizontal: true, vertical: false)
            if let next {
                PlayerNextFooter(title: next.title, artist: next.artist, coverURL: next.coverURL) {
                    openQueue(from: .footer)
                }
                .accessibilityFocused($entryFocus, equals: .footer)
            }
        }
        .font(TrackLine.time)
        .foregroundStyle(onArt ? Color(PlayerMetrics.Bottom.timeColor) : Theme.textSecondary)
        .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { timeRowHeight = $0 }
    }

    /// На обложке полоса толще, а до транспорта больше воздуха; в полном тексте геометрия прежняя.
    private var bottomBlock: some View {
        let m = PlayerMetrics.Bottom.self
        let next = footerTrack
        return VStack(spacing: 0) {
            PlayerTimelineSlider(scrubbing: scrubbing, showLyrics: showLyrics)
                .padding(.horizontal, m.edgeInset)
            timeRow(next: next)
                .padding(.top, next == nil ? m.timeToBar : PlayerFooterGeometry.nextRowTopGap)
                .padding(.horizontal, m.edgeInset)
            transport
                .padding(.top, m.transportToTime + (showLyrics ? 0 : m.coverTransportExtra))
                .padding(.horizontal, m.edgeInset)
            if VisualBeta.enabled && style == .standard && !showLyrics &&
                playerSize.height >= 720 && !dynamicType.isAccessibilitySize {
                HStack(spacing: Sp.s3) {
                    Image(systemName: "speaker.fill").accessibilityHidden(true)
                    VisualSystemVolume(tint: UIColor(primaryColor))
                        .frame(maxWidth: .infinity).frame(height: 32)
                    Image(systemName: "speaker.wave.3.fill").accessibilityHidden(true)
                }
                .font(.system(size: 13, weight: .medium))
                .foregroundStyle(primaryColor.opacity(0.82))
                .frame(height: 44)
                .padding(.horizontal, m.edgeInset)
            }
            Group {
                if VisualBeta.enabled && style == .standard && !showLyrics {
                    visualTools
                } else { iconCapsule }
            }
                .padding(.top, m.capsuleToTransport)
                .padding(.horizontal, m.capsuleSideInset)
        }
        .padding(.top, PlayerMetrics.Title.toBar)
        .padding(.bottom, -PlayerMetrics.Bottom.capsuleOverlap(safeBottom: safeBottom))
        .buttonStyle(PressableStyle(scale: PlayerControlsLayout.pressedScale))
    }

    private var visualTools: some View {
        HStack(spacing: 0) {
            lyricsButton
            Menu {
                Button { present(.sound, from: .sound) } label: {
                    Label(t("Звук"), systemImage: "slider.horizontal.3")
                }
                Button { present(.speed, from: .sound) } label: {
                    Label(t("Скорость и тональность"), systemImage: "speedometer")
                }
            } label: {
                capsuleCell {
                    SonarIcon(.equalizer, size: 23).foregroundStyle(primaryColor)
                }
            }
            .accessibilityLabel(t("Звук"))
            .accessibilityHint(t("Скорость и тональность"))
            .accessibilityFocused($entryFocus, equals: .sound)
            .accessibilityIdentifier("player.quickSound")
            if playerSize.width >= 340 {
                AudioRouteButton(tint: UIColor(primaryColor))
                    .frame(maxWidth: .infinity)
                    .frame(height: 44)
            }
            Button { openQueue() } label: {
                capsuleCell { SonarIcon(.queue, size: 24).foregroundStyle(primaryColor) }
            }
            .accessibilityLabel(t("Очередь"))
        }
        .padding(.horizontal, Sp.s2)
        .frame(height: PlayerMetrics.Bottom.capsuleHeight)
    }

    /// Одна капсула из пяти равных колонок: Любимые, плейлист, текст песни, звук, скорость. Колонка нажимается вся.
    private var iconCapsule: some View {
        let c = PlayerMetrics.Bottom.IconCapsule.self
        return HStack(spacing: 0) {
            likeButton
            addButton
            lyricsButton
            soundButton
            speedButton
        }
        .padding(.horizontal, c.innerPadding)
        .frame(height: PlayerMetrics.Bottom.capsuleHeight)
        .background { PlayerSurfaceFill(shape: RoundedRectangle(cornerRadius: c.radius, style: .continuous), role: .controls) }
    }

    /// Колонка капсулы: на всю свою долю ширины, высота кнопки, нажимается вся.
    private func capsuleCell<Content: View>(@ViewBuilder _ content: () -> Content) -> some View {
        content()
            .frame(maxWidth: .infinity)
            .frame(height: PlayerMetrics.Bottom.IconCapsule.button)
            .contentShape(Rectangle())
    }

    /// ♥ — как раньше: лайк / снять лайк; лайк — акцент, заливка.
    @ViewBuilder
    private var likeButton: some View {
        if let track = engine.current {
            let liked = library.isLiked(track)
            Button { withAnimation(Motion.spring) { library.toggleLike(track) } } label: {
                capsuleCell {
                    SonarIcon(.heart, filled: liked, size: PlayerMetrics.Bottom.IconCapsule.heartIcon)
                        .foregroundStyle(liked ? capsuleAccent : capsuleIconColor)
                }
            }
            .accessibilityLabel(t(liked ? "Убрать из Любимых" : "В Любимые"))
        } else {
            capsuleCell { Color.clear }
        }
    }

    /// ＋ — в плейлист.
    private var addButton: some View {
        Button {
            if let track = engine.current { present(.add(track), from: .add) }
        } label: {
            capsuleCell {
                SonarIcon(.plus, size: PlayerMetrics.Bottom.IconCapsule.addIcon)
                    .foregroundStyle(capsuleIconColor)
            }
        }
        .disabled(engine.current == nil)
        .accessibilityLabel(t("Добавить в плейлист"))
        .accessibilityFocused($entryFocus, equals: .add)
    }

    /// Значок текста: тап — текст ⇄ обложка, зажать — меню текста; с открытым текстом — белый круг. Нет текста — серая.
    @ViewBuilder
    private var lyricsButton: some View {
        let c = PlayerMetrics.Bottom.IconCapsule.self
        // текста нет (поиск закончился ничем) — значок текста серый и не открывает пустой экран; «Найти заново» — в меню текста
        // (долгое нажатие), FIXES Э5б §1.5. Пока ищется — обычная, по тапу экран загрузки
        let noLyrics = !showLyrics && !lyricsStore.loading && lyricsStore.failed != nil
            && lyricsStore.trackRef == engine.current?.ref
        capsuleCell {
            ZStack {
                if showLyrics {
                    Circle().fill(Color(c.lyricsActiveCircleFill))
                        .frame(width: c.lyricsActiveCircle, height: c.lyricsActiveCircle)
                }
                Group {
                    if VisualBeta.enabled && style == .standard {
                        Image(systemName: "quote.bubble").font(.system(size: 22, weight: .medium))
                    } else {
                        SonarIcon(.lyrics, size: showLyrics ? c.lyricsActiveIcon : c.lyricsIcon)
                    }
                }
                    .foregroundStyle(showLyrics ? Color(c.lyricsActiveIconColor)
                        : noLyrics ? capsuleIconColor.opacity(0.5) : capsuleIconColor)
            }
        }
        .scaleEffect(lyricsPressed ? PlayerControlsLayout.pressedScale : 1)
        .animation(Motion.spring, value: lyricsPressed)
        .onTapGesture {
            guard !noLyrics else { return }
            Haptics.tap(); touched(); showLyrics.toggle()
        }
        .onLongPressGesture(minimumDuration: 0.45) {
            Haptics.hold()
            touched()
            openLyricsMenu()
        } onPressingChanged: { lyricsPressed = $0 }
        .accessibilityElement()
        .accessibilityAddTraits(showLyrics ? AccessibilityTraits([.isButton, .isSelected]) : .isButton)
        .accessibilityLabel(t("Текст песни"))
        .accessibilityFocused($entryFocus, equals: .lyrics)
        .accessibilityHint(noLyrics ? t("Текста нет") : "")
        .accessibilityAction(named: t("Меню текста")) { openLyricsMenu() }
    }

    /// Единственная кнопка звука в нижней капсуле; открывается с эквалайзера независимо от прошлой вкладки.
    private var soundButton: some View {
        Button { present(.sound, from: .sound) } label: {
            capsuleCell {
                SonarIcon(.equalizer, size: PlayerMetrics.Bottom.IconCapsule.equalizerIcon)
                    .foregroundStyle(capsuleIconColor)
            }
        }
        .accessibilityLabel(t("Звук"))
        .accessibilityFocused($entryFocus, equals: .sound)
        .accessibilityHint(PlayerSoundSection.allCases.map { t($0.title) }.joined(separator: ", "))
        .accessibilityIdentifier("player.quickSound")
    }

    /// «1×» — число, не значок: скорость, акцент — если скорость ≠ 1 или тон сдвинут. Открывает лист скорости и тона.
    private var speedButton: some View {
        let c = PlayerMetrics.Bottom.IconCapsule.self
        let label = engine.inRoom ? RoomSpeedControl.value(Double(engine.displayRate))
            : PlayerControlsLayout.speedLabel(rate: engine.displayRate)
        let changed = PlayerControlsLayout.speedChanged(rate: engine.displayRate, semitones: engine.displaySemitones)
        return Button { present(.speed, from: .speed) } label: {
            capsuleCell {
                Text(label)
                    .font(.system(size: c.speedFont, weight: .semibold).monospacedDigit())
                    .kerning(c.speedTracking)
                    .frame(height: c.speedLine)
                    .foregroundStyle(changed ? capsuleAccent : capsuleIconColor)
            }
        }
        .accessibilityLabel(t("Скорость и тональность"))
        .accessibilityFocused($entryFocus, equals: .speed)
        .accessibilityValue(engine.inRoom ? t("В комнате {speed}", ["speed": label]) : label)
    }

    /// Метка загрузки на «⋮» шапки (там же «Скачать» / «Удалить загрузку», `TrackSheet.downloadRow`): кольцо, пока
    /// качается, точка акцента, когда скачан. Раньше жила на «⋯» в нижней группе — его убрали (владелец 2026-12-07).
    @ViewBuilder
    private func downloadMark(_ ref: String?) -> some View {
        let downloads = DownloadStore.shared
        if let ref, let progress = downloads.progress[ref] {
            ZStack {
                Circle().stroke(Theme.textSecondary.opacity(0.4), lineWidth: 2)
                Circle().trim(from: 0, to: max(0.12, progress))
                    .stroke(Theme.accent, style: StrokeStyle(lineWidth: 2, lineCap: .round))
                    .rotationEffect(.degrees(-90))
            }
            .frame(width: 10, height: 10)
            .offset(x: -6, y: 6)
        } else if let ref, downloads.isDownloaded(ref) {
            Circle().fill(Theme.accent)
                .frame(width: 7, height: 7)
                .offset(x: -8, y: 8)
        }
    }

    /// Подпись «⋮» для VoiceOver: «Меню трека» и состояние загрузки.
    private func menuLabel(_ ref: String?) -> String {
        let downloads = DownloadStore.shared
        guard let ref else { return t("Меню трека") }
        let note: String? = downloads.progress[ref] != nil ? t("Скачивается…") : downloads.isDownloaded(ref) ? t("Скачано") : nil
        return note.map { "\(t("Меню трека")), \($0)" } ?? t("Меню трека")
    }

    /// Транспорт ⟲ ⏮ ▶ ⏭ ⤮ без капсулы: пять кнопок равными промежутками по всей ширине (`space-between`), высота 64.
    private var transport: some View {
        let m = PlayerMetrics.Bottom.Transport.self
        return HStack(spacing: 0) {
            Button { engine.cycleRepeat() } label: {
                PlayerToggleIcon(
                    icon: RepeatUI.icon(engine.repeatMode),
                    active: engine.repeatMode != .off,
                    stateKey: engine.repeatMode.rawValue,
                    size: m.toggleIcon,
                    inactiveColor: secondaryColor
                )
                .frame(width: m.toggleFrame, height: m.toggleFrame)
                .contentShape(Rectangle())
            }
            .accessibilityLabel(t("Повтор"))
            .accessibilityValue(RepeatUI.value(of: t(RepeatUI.labelKey(engine.repeatMode))))
            Spacer(minLength: 0)
            Button { Haptics.trackStep(at: engine.pos) { engine.previous() } } label: { skipIcon(.prev) }
                .buttonStyle(PressableStyle(scale: PlayerControlsLayout.pressedScale, haptic: false))
            Spacer(minLength: 0)
            Button(action: togglePlayback) {
                playButton
                    .frame(width: m.playCircle, height: m.playCircle)
            }
            .accessibilityLabel(t(engine.transportPlaying ? "Пауза" : "Играть"))
            Spacer(minLength: 0)
            Button { Haptics.trackStep(at: engine.pos) { engine.next() } } label: { skipIcon(.next) }
                .buttonStyle(PressableStyle(scale: PlayerControlsLayout.pressedScale, haptic: false))
            Spacer(minLength: 0)
            Button { engine.toggleShuffle() } label: {
                PlayerToggleIcon(icon: .shuffle, active: engine.shuffle, stateKey: "\(engine.shuffle)",
                                 size: m.toggleIcon, inactiveColor: secondaryColor)
                    .frame(width: m.toggleFrame, height: m.toggleFrame)
                    .contentShape(Rectangle())
            }
            .accessibilityLabel(t("Перемешивание"))
            .accessibilityValue(RepeatUI.value(of: t(RepeatUI.shuffleKey(engine.shuffle))))
        }
        .frame(height: PlayerMetrics.Bottom.transportHeight)
    }

    private func skipIcon(_ icon: IconName) -> some View {
        let m = PlayerMetrics.Bottom.Transport.self
        return SonarIcon(icon, filled: true, size: m.skipIcon)
            .foregroundStyle(onArt ? Color(m.skipColor) : Theme.text)
            .frame(width: m.skipFrame, height: m.skipFrame)
            .contentShape(Rectangle())
    }

    /// «Играть» в стиле `player.play_button`: круг (по умолчанию), квадрат со скруглением или просто значок.
    /// Круг — белый 64 со значком 30 цвета #0a0a0a (PLAYER_D4 §2.1); квадрат и «без фона» рисуются как раньше и
    /// сжимаются до тех же 64.
    @ViewBuilder
    private var playButton: some View {
        let m = PlayerMetrics.Bottom.Transport.self
        let shrink = m.playCircle / PlayerControlsLayout.playDrawn
        switch PlayButtonStyle.current(settings) {
        case .circle:
            SonarIcon(engine.transportPlaying ? .pause : .play, filled: true, size: m.playIcon)
                .contentTransition(.opacity)
                .foregroundStyle(onArt ? Color(m.playIconColor) : Theme.isLight ? Theme.text : Color.black)
                .frame(width: m.playCircle, height: m.playCircle)
                // на картинке — белый круг макета; в «Обычном» и «Пластинке» — как было до Д4 (тема)
                .background(onArt ? Color(m.playCircleFill) : Theme.isLight ? Color.black.opacity(0.08) : Color.white,
                            in: Circle())
                .transition(.scale(scale: 0.8).combined(with: .opacity))
        case .square:
            SonarIcon(engine.transportPlaying ? .pause : .play, filled: true, size: 34)
                .contentTransition(.opacity)
                .foregroundStyle(Theme.accentInk)
                .frame(width: 70, height: 70)
                .background(Theme.accent, in: RoundedRectangle(cornerRadius: 22, style: .continuous))
                .shadow(color: Theme.glow.opacity(0.4), radius: 16, y: 4)
                .scaleEffect(shrink)
                .transition(.scale(scale: 0.8).combined(with: .opacity))
        case .clean:
            SonarIcon(engine.transportPlaying ? .pause : .play, filled: true, size: 46)
                .contentTransition(.opacity)
                .foregroundStyle(Theme.text)
                .frame(width: 72, height: 72)
                .scaleEffect(shrink)
                .transition(.scale(scale: 0.8).combined(with: .opacity))
        }
    }

    static func time(_ seconds: Double) -> String {
        let total = Int(max(0, seconds.isFinite ? seconds : 0))
        return String(format: "%d:%02d", total / 60, total % 60)
    }
}

/// Частые тики позиции (4 Гц) читают только элементы времени и строки текста.
private struct PlayerTimelinePositionText: View {
    @Environment(PlaybackEngine.self) private var engine
    let scrubbing: PlayerScrubReadout

    var body: some View {
        Text(FullPlayerView.time(scrubbing.position ?? engine.position))
    }
}

private struct PlayerTimelineSlider: View {
    @Environment(PlaybackEngine.self) private var engine
    @Environment(SettingsStore.self) private var settings
    @Environment(Router.self) private var router
    let scrubbing: PlayerScrubReadout
    let showLyrics: Bool

    private var playbackKey: RelativeTimelineScrub.Key? {
        guard router.playerOpen, !RemoteControl.shared.isActive, engine.duration > 0,
              let ref = engine.current?.ref else { return nil }
        return .init(ref: ref, generation: engine.timelineGeneration)
    }

    private var timelinePlayback: RelativeTimelineScrub.Playback? {
        guard let key = playbackKey else { return nil }
        return .init(key: key, position: engine.position, duration: engine.duration)
    }

    var body: some View {
        let value = scrubbing.position ?? engine.position
        let fraction = engine.duration > 0 ? min(1, max(0, value / engine.duration)) : 0
        return PlayerSlider(style: .current(settings), fraction: fraction, playing: engine.isPlaying,
                            seed: engine.current?.ref ?? "", scrubbing: scrubbing.position != nil,
                            extraThickness: showLyrics ? 0 : PlayerMetrics.Bottom.coverBarExtra,
                            showsWaveform: settings.bool("player.waveform"),
                            touch: .init(playback: { timelinePlayback },
                                         preview: { scrubbing.update($0) },
                                         seek: { position, key in
                                             guard playbackKey == key else { return }
                                             engine.userSeek(to: position)
                                         }))
            // В режиме обложки линия и её рамка на 2 pt толще, касание остаётся шире.
            // «Волновой» выше линии и держит свою высоту
            .frame(height: SliderStyle.current(settings) == .wave_bars ? nil : PlayerMetrics.Bottom.barHeight
                   + (showLyrics ? 0 : PlayerMetrics.Bottom.coverBarExtra))
            .animation(Motion.spring, value: SliderStyle.current(settings))
            .onChange(of: playbackKey) { _, _ in scrubbing.update(nil) }
            .onDisappear { scrubbing.update(nil) }
    }

}

/// Реальная текущая строка под названием. Без непустой синхронной строки места не занимает.
/// Только этот подвид читает часы, чтобы обложка не перерисовывалась четыре раза в секунду.
private struct PlayerLiveLyricPeek: View {
    @Environment(PlaybackEngine.self) private var engine
    @Environment(\.scenePhase) private var scenePhase
    let track: Track
    let lyricsStore: LyricsStore
    let sideInset: CGFloat
    let onTap: @MainActor () -> Void

    var body: some View {
        if scenePhase == .active, lyricsStore.trackRef == track.ref, lyricsStore.lyrics?.synced == true {
            let peek = peekState(track)
            if peek.isVisible {
                LyricPeekLine(peek: peek, onTap: onTap)
                    .padding(.horizontal, sideInset)
                    .padding(.top, Sp.s1)
                    .id(peek.ref)
                    .transition(.identity)
            }
        }
    }

    /// Что показать под названием: звучащая строка синхронного текста (в проигрыше — ближайшая следующая), иначе пусто.
    /// Привязано к ref трека, который играет сейчас, — поздний ответ для прошлого трека строку не покажет.
    private func peekState(_ track: Track) -> LyricPeek {
        let failure = lyricsStore.failed.map { (message: String) -> LyricPeek.Failure in message == LyricsStore.notFound ? .notFound : .other }
        return LyricPeek.resolve(
            currentRef: track.ref, storeRef: lyricsStore.trackRef, loading: lyricsStore.loading, failed: failure,
            lyrics: lyricsStore.lyrics, time: engine.position + lyricsStore.offset(for: track.ref))
    }

}

/// Скорость (`photo_30`): крупно 1.0×, кнопки 0.75 · 1 · 1.25 · 1.5 · 2, шаги ползунком, «Запомнить» для трека.
/// Лист скорости: скорость, тон (свой или связанный со скоростью — slowed), реверб, «Для этого трека».
/// Таймер сна — в меню трека «⋮» (PLAYER_D4 §4). Звук трека запоминается вместе с кривой эквалайзера и едет на все устройства (`TrackSound`).
struct SpeedSheet: View {
    @Environment(PlaybackEngine.self) private var engine
    private let presets: [Float] = [0.75, 1, 1.25, 1.5, 2]
    /// Значение под пальцем на барабане, пока тянешь (звук при этом не трогаем — применится при отпускании).
    @State private var rateDrag: Double?
    @State private var pitchDrag: Double?

    /// Скорость на экране: тянут её — то, что под пальцем; тон связан и тянут тон — скорость из тона вживую.
    private var shownRate: Double {
        if let rateDrag { return rateDrag }
        if engine.pitchLinked, let pitchDrag {
            return min(2, max(0.5, (TrackSound.pitchRatio(pitchDrag) * 100).rounded() / 100))
        }
        return Double(engine.editableRate)
    }

    /// Тон на экране: тянут его — под пальцем; связан со скоростью и тянут скорость — тон из скорости вживую
    /// (раньше второй барабан стоял на месте, пока палец не отпустят).
    private var shownSemitones: Double {
        if let pitchDrag { return pitchDrag }
        if engine.pitchLinked, let rateDrag { return TrackSound.linkedSemitones(rateDrag) }
        return engine.semitones
    }
    @State private var reverbDrag: Double?
    /// Оплата включена, а Sonar Deep нет: реверб и пространство с 3D закрыты (docs/DEEP.md, как ПК `SpeedButton`).
    private var deepLocked: Bool { SonarDeep.locked(SonarDeep.mine()) }

    /// 1 → «1.0×», 1.25 → «1.25×», 1.5 → «1.5×».
    static func label(_ rate: Float) -> String {
        let text = String(format: "%.2f", rate)
        return (text.hasSuffix("0") ? String(text.dropLast()) : text) + "×"
    }

    var body: some View {
        ScrollView {
        VStack(spacing: 18) {
            if engine.inRoom {
                RoomSpeedControl(live: .shared).padding(.top, 22)
            } else {
                personalSpeed
            }
            tempoControls
        }
        .padding(.horizontal, 18)
        .padding(.bottom, 24)
        .animation(Motion.spring, value: engine.editableRate)
        .animation(Motion.spring, value: engine.reverb > 0)
        .animation(Motion.spring, value: engine.space)
        .animation(Motion.spring, value: engine.hasTrackSound)
        }
        .scrollIndicators(.hidden)
    }

    @ViewBuilder private var personalSpeed: some View {
        if VisualBeta.enabled {
            HStack {
                Text(t("Скорость")).font(.title3.bold())
                Spacer()
                Text(Self.label(Float(shownRate)))
                    .font(.title2.monospacedDigit().bold())
                    .foregroundStyle(VisualBeta.accent)
                    .contentTransition(.numericText(value: shownRate))
            }
            .padding(.top, Sp.s4)
        } else {
            Text(Self.label(Float(shownRate)))
                .font(.system(size: 54, weight: .heavy).monospacedDigit())
                .foregroundStyle(Theme.text)
                .contentTransition(.numericText(value: shownRate))
                .padding(.top, 22)
        }
        HStack(spacing: 8) {
            ForEach(presets, id: \.self) { value in
                Button { withAnimation(Motion.spring) { engine.setRate(value) } } label: {
                    Text(String(format: "%g×", value))
                        .font(.system(size: 14, weight: .semibold))
                        .foregroundStyle(engine.editableRate == value ? Theme.accentInk : Theme.text)
                        .frame(maxWidth: .infinity, minHeight: VisualBeta.enabled ? 44 : 38)
                        .background(engine.editableRate == value ? AnyShapeStyle(VisualBeta.enabled ? VisualBeta.accent : Theme.text) : AnyShapeStyle(Color.white.opacity(0.08)), in: RoundedRectangle(cornerRadius: VisualBeta.enabled ? 12 : 20))
                }
                .buttonStyle(PressableStyle(scale: 0.92))
            }
        }
        // скорость — «барабан», как на ПК: шаг 0.01, деление каждые 0.05, подпись каждые 0.25
        DrumRuler(value: rateDrag == nil ? shownRate : Double(engine.editableRate), range: 0.5 ... 2, step: 0.01, medium: 5, major: 25,
                  label: { VisualBeta.enabled ? "" : String(format: "%g×", $0) }, reset: 1,
                  onPreview: { rateDrag = $0 }) { engine.setRate(Float($0)) }
            .accessibilityLabel(t("Скорость"))
    }

    @ViewBuilder private var personalPitch: some View {
        HStack(spacing: 12) {
            Text(t("Тон"))
                .font(.system(size: 16, weight: .medium))
                .foregroundStyle(Theme.text)
            Spacer()
            stepButton(.dash, label: t("Тон ниже")) { engine.setPitch(engine.semitones - 0.5) }
            Text(Self.pitchLabel(shownSemitones))
                .font(.system(size: 16, weight: .semibold).monospacedDigit())
                .foregroundStyle(Theme.text)
                .contentTransition(.numericText(value: shownSemitones))
                .frame(minWidth: 66)
                .onTapGesture(count: 2) { withAnimation(Motion.spring) { engine.setPitch(0) } }
            stepButton(.plus, label: t("Тон выше")) { engine.setPitch(engine.semitones + 0.5) }
        }
        .padding(.top, 8)
        .animation(Motion.spring, value: engine.semitones)
        // тон — «барабан»: шаг 0.1 пт, деление каждые 0.5, подпись каждый полутон
        DrumRuler(value: pitchDrag == nil ? shownSemitones : engine.semitones, range: -12 ... 12, step: 0.1, medium: 5, major: 10,
                  label: { st in
                      let n = Int(st.rounded())
                      return n == 0 ? "0" : (n > 0 ? "+" : "−") + "\(abs(n))"
                  }, onPreview: { pitchDrag = $0 }) { engine.setPitch($0) }
            .accessibilityLabel(t("Тон"))
            .padding(.bottom, 10)
        Divider().overlay(Theme.line)
        toggleRow(t("Связать тон со скоростью"), t("Slowed / sped up: скорость меняет высоту звука"),
                  isOn: Binding(get: { engine.pitchLinked }, set: { engine.setPitchLinked($0) }))
    }

    /// Сила реверба, к которой он вернётся, когда его снова включат.
    @State private var reverbStrength = 0.35

    /// Тон, связь тона со скоростью, реверб и «Для этого трека» (как меню скорости ПК, `SpeedButton.svelte`).
    @ViewBuilder
    private var tempoControls: some View {
        VStack(spacing: 0) {
            if engine.inRoom {
                Text(t("В комнате тон не меняется. Твои настройки вернутся после выхода."))
                    .font(.subheadline).foregroundStyle(Theme.textSecondary)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.bottom, 12)
            } else {
                personalPitch
            }
            Divider().overlay(Theme.line)
            toggleRow(t("Реверберация"), deepLocked ? t("Только с Sonar Deep") : t("Атмосферное пространство и объёмная глубина"),
                      isOn: Binding(get: { engine.reverb > 0 && !deepLocked }, set: { on in
                          engine.setReverb(on ? max(0.05, reverbStrength) : 0)
                      }))
                .disabled(deepLocked)
            if engine.reverb > 0 && !deepLocked {
                HStack(spacing: 12) {
                    // сила реверба — «барабан»: шаг 1 %, подпись каждые 25 %, двойной тап — 35 %, как на ПК
                    DrumRuler(value: engine.reverb, range: 0.01 ... 1, step: 0.01, medium: 5, major: 25,
                              label: { "\(Int(($0 * 100).rounded())) %" }, reset: 0.35, height: 50,
                              onPreview: { reverbDrag = $0 }) { value in
                        reverbStrength = value
                        engine.setReverb(value)
                    }
                    .accessibilityLabel(t("Реверберация"))
                    Text("\(Int(((reverbDrag ?? engine.reverb) * 100).rounded())) %")
                        .font(.system(size: 14, weight: .semibold).monospacedDigit())
                        .foregroundStyle(Theme.textSecondary)
                        .contentTransition(.numericText(value: reverbDrag ?? engine.reverb))
                        .frame(width: 48, alignment: .trailing)
                }
                .padding(.bottom, 8)
                .transition(.opacity.combined(with: .move(edge: .top)))
            }
            Divider().overlay(Theme.line)
            toggleRow(t("Пространство"),
                      t("Звук плавно кружит вокруг головы. Чем больше D, тем шире, глубже и живее движение. Лучше в наушниках"),
                      isOn: Binding(get: { engine.space > 0 }, set: { engine.setSpaceOn($0) }),
                      titleIcon: .sparkles)
            if engine.space > 0 {
                // как ПК: шесть чипов по опорным точкам таблицы (`SpaceParams.table`), промежуточные D — из синка
                HStack(spacing: 6) {
                    ForEach(SpaceParams.presets, id: \.self) { d in
                        Button {
                            withAnimation(Motion.spring) { engine.setSpace(d) }
                            Haptics.select()
                        } label: {
                            Text(SpaceParams.label(d))
                                .font(.system(size: 13, weight: .semibold).monospacedDigit())
                                .foregroundStyle(engine.space == d ? Theme.accentInk : Theme.text)
                                .frame(maxWidth: .infinity, minHeight: 34)
                                .background(engine.space == d ? AnyShapeStyle(Theme.text) : AnyShapeStyle(Color.white.opacity(0.08)), in: Capsule())
                        }
                        .buttonStyle(PressableStyle(scale: 0.92))
                        .disabled(deepLocked && d >= SonarDeep.deepSpaceFrom)
                        .opacity(deepLocked && d >= SonarDeep.deepSpaceFrom ? 0.4 : 1)
                        .accessibilityAddTraits(engine.space == d ? .isSelected : [])
                    }
                }
                .padding(.bottom, 10)
                .transition(.opacity.combined(with: .move(edge: .top)))
            }
            if engine.current != nil {
                Divider().overlay(Theme.line)
                toggleRow(t("Для этого трека"), t("Скорость, тон, реверб, пространство и эквалайзер: только у этого трека и на всех твоих устройствах"),
                          isOn: Binding(get: { engine.hasTrackSound }, set: { engine.setTrackSound($0) }))
            }
        }
        .padding(.horizontal, 14)
        .background(Color.white.opacity(0.06), in: RoundedRectangle(cornerRadius: 18, style: .continuous))
        // поток HLS AVPlayer играет мимо обработки звука — честно говорим, что из этого слышно
        if engine.isHLS, (!engine.pitchLinked && engine.pitch != 0) || engine.reverb > 0 || engine.space > 0 {
            HintCard(icon: .info, text: t("Этот трек идёт потоком HLS, поэтому свой тон, реверб и пространство на нём не слышны. Slowed со связанным тоном работает"))
                .transition(.opacity)
        }
    }

    /// −1.5 → «−1.5 st», 0 → «0 st».
    nonisolated static func pitchLabel(_ semitones: Double) -> String {
        let value = (semitones * 10).rounded() / 10
        if value == 0 { return "0 st" }
        return (value > 0 ? "+" : "−") + String(format: "%.1f", abs(value)) + " st"
    }

    private func stepButton(_ icon: IconName, label: String, action: @escaping @MainActor () -> Void) -> some View {
        Button {
            withAnimation(Motion.spring) { action() }
            Haptics.select()
        } label: {
            SonarIcon(icon, size: 16)
                .foregroundStyle(Theme.text)
                .frame(width: 36, height: 36)
                .background(Color.white.opacity(0.08), in: Circle())
                .frame(width: 44, height: 44)
                .contentShape(Rectangle())
        }
        .buttonStyle(PressableStyle(scale: 0.88))
        .accessibilityLabel(label)
    }

    private func toggleRow(_ title: String, _ subtitle: String, isOn: Binding<Bool>, titleIcon: IconName? = nil) -> some View {
        Toggle(isOn: Binding(get: { isOn.wrappedValue }, set: { value in
            withAnimation(Motion.spring) { isOn.wrappedValue = value }
            Haptics.select()
        })) {
            VStack(alignment: .leading, spacing: 2) {
                HStack(spacing: 5) {
                    Text(title)
                        .font(.system(size: 16, weight: .medium))
                    if let titleIcon {
                        SonarIcon(titleIcon, size: 15)
                    }
                }
                .foregroundStyle(Theme.text)
                Text(subtitle)
                    .font(.system(size: 13))
                    .foregroundStyle(Theme.textSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
        .tint(Theme.accent)
        .padding(.vertical, 10)
    }
}

/// Очередь (`photo_2, 3`): контекст сверху, разделы Ранее · Сейчас играет · Далее, открыт на текущем.
/// Вид строк — `queue.view` (обычный — без обложек), свайпы по «Далее» — Профиль → Жесты → Очередь.
private struct RemainingQueueTime: View {
    @Environment(PlaybackEngine.self) private var engine
    let estimate: QueueTime
    var body: some View {
        Text(estimate.label(at: engine.position))
            .sonarFont(.meta, mono: true)
            .foregroundStyle(Theme.textSecondary)
    }
}

struct QueueSheet: View {
    @AppStorage(LookKey.largeTypePreview) private var largeType = false
    @Environment(\.accessibilityReduceTransparency) private var reduceTransparency
    @Environment(\.colorSchemeContrast) private var contrast
    @Environment(PlaybackEngine.self) private var engine
    @Environment(SettingsStore.self) private var settings
    @Environment(Router.self) private var router
    @Environment(ChromeState.self) private var chrome
    @Environment(\.dismiss) private var dismiss
    enum QueueFocus: Hashable { case current, shelf, row(QueueUpcomingSelection?) }

    /// Один набор правок на обе ширины. При повороте меняется только представление очереди.
    @Observable @MainActor final class Panel {
        var savedQueue: String?
        var showingShelf = false
        var draftName = ""
        var editingName = false
        var requestedFocus: QueueFocus?
        var lastFocus: QueueFocus?
        var choosing = false
        var selected = Set<QueueUpcomingSelection>()
        var rangeStart: QueueUpcomingSelection?
        var pendingUndo: QueueBatchEdit?
        var clearSelection = Set<QueueUpcomingSelection>()
        var confirmingClear = false
        var engaged: Bool { choosing || showingShelf || lastFocus != nil }
    }

    @Bindable var panel: Panel
    var embedded = false
    @AccessibilityFocusState(for: .voiceOver) private var focus: QueueFocus?
    @Environment(\.accessibilityVoiceOverEnabled) private var voiceOver

    private var textAccent: Color {
        let prefs = PlayerSurfacePreferences.current(settings)
        let glass = prefs.effectiveMaterial(reduceTransparency: reduceTransparency,
                                             increasedContrast: contrast == .increased) == .glass
        return Color(PlayerSurfacePalette.queueTextAccent(ThemeStore.shared.tokens,
                                                          tintAlpha: glass ? prefs.tintAlpha : 1))
    }

    var body: some View {
        NavigationStack {
            ScrollViewReader { proxy in
                let history = engine.history
                let upcoming = engine.upNext
                let rows = QueueUpcomingSelection.rows(queue: engine.roomQueueGeneration, order: engine.order, pos: engine.pos)
                // где кончилась твоя очередь и пошли похожие автоплея (в сыгранном и в «Далее»)
                let boundary = QueueAutoplay.playedBoundary(engine.order.prefix(history.count + 1), automatic: engine.autoIndices)
                let autoAt = QueueAutoplay.tailStart(engine.order.suffix(upcoming.count), automatic: engine.autoIndices)
                List {
                    if let savedQueue = panel.savedQueue {
                        Button {
                            // открыть сохранённое: шторку и плеер — закрыть, плейлист — во вкладке
                            if !embedded { dismiss() }
                            router.playerOpen = false
                            router.push(.sonarPlaylist(id: savedQueue), on: chrome.tab, chrome: chrome)
                        } label: {
                            HStack(spacing: Sp.s2) {
                                SonarIcon(.check, size: 16).foregroundStyle(Theme.accent)
                                Text(t("Очередь сохранена")).sonarFont(.small, weight: .semibold)
                                Spacer()
                                Text(t("Открыть")).sonarFont(.small, weight: .bold).foregroundStyle(Theme.accent)
                            }
                        }
                        .listRowBackground(Color.clear)
                        .transition(.opacity)
                    }
                    if !history.isEmpty {
                        // «Ранее» — как раздел очереди на странице плеера ПК (одно название на обеих платформах)
                        Section {
                            ForEach(Array(history.enumerated()), id: \.offset) { index, track in
                                if index == boundary { autoLine }
                                if let selection = engine.historySelection(at: index), !engine.inRoom {
                                    Button { engine.jump(toHistory: selection) } label: {
                                        row(track, automatic: automatic(at: index), history: .replayable)
                                    }
                                        .buttonStyle(.plain)
                                        .disabled(engine.playbackBlocked)
                                        .listRowInsets(trackInsets)
                                } else {
                                    row(track, automatic: automatic(at: index), history: .unavailable).listRowInsets(trackInsets)
                                }
                            }
                        } header: {
                            Text(t("Ранее"))
                        }
                    }
                    if let current = engine.current {
                        Section(VisualBeta.enabled && !engine.contextLabel.isEmpty ? t("Сейчас играет") + " · " + engine.contextLabel : t("Сейчас играет")) {
                            if boundary == history.count { autoLine }
                            VStack(alignment: .leading, spacing: Sp.s1) {
                                if VisualBeta.enabled && QueueView.current(settings) == .extended && !engine.isInAuto {
                                    VisualSongHeader(track: current)
                                        .padding(.vertical, Sp.s1)
                                } else {
                                    row(current, playing: true, automatic: engine.isInAuto)
                                }
                                RemainingQueueTime(estimate: engine.queueTime)
                            }
                            .id(QueueFocus.current)
                            .accessibilityElement(children: .combine)
                            .accessibilityFocused($focus, equals: .current)
                            .listRowInsets(trackInsets)
                        }
                    }
                    if panel.choosing {
                        Section(t("Далее")) {
                            let entries = rows.map(\.id)
                            ForEach(Array(entries.enumerated()), id: \.element) { offset, entry in
                                if upcoming.indices.contains(offset) {
                                    Button {
                                        if panel.selected.insert(entry).inserted { panel.rangeStart = entry }
                                        else {
                                            panel.selected.remove(entry)
                                            if panel.rangeStart == entry { panel.rangeStart = nil }
                                        }
                                    } label: {
                                        HStack {
                                            SonarIcon(.check, size: 16)
                                                .foregroundStyle(panel.selected.contains(entry) ? Theme.accent : Theme.textTertiary)
                                            plannedRow(upcoming[offset], entry: entry, offset: offset, automatic: engine.autoIndices.contains(entry.trackIndex))
                                        }
                                    }
                                    .buttonStyle(.plain)
                                    .accessibilityAddTraits(panel.selected.contains(entry) ? .isSelected : [])
                                    .accessibilityValue(ordinal(offset))
                                    .contextMenu { rangeAction(entry, in: entries) }
                                    .accessibilityActions {
                                        rangeAction(entry, in: entries)
                                        rowActions(entry, offset: offset)
                                    }
                                    .accessibilityFocused($focus, equals: .row(entry))
                                    .id(QueueFocus.row(entry))
                                    .disabled(engine.holdsNextForEdit && offset == 0)
                                    .moveDisabled(engine.holdsNextForEdit && offset == 0)
                                    .listRowInsets(trackInsets)
                                }
                            }
                            .onMove { offsets, destination in
                                guard let move = QueueGroupDrag.move(rows: entries, selected: panel.selected,
                                                                     offsets: offsets, destination: destination,
                                                                     hold: engine.holdsNextForEdit) else { return }
                                apply(move.group, move.action)
                            }
                        }
                    } else if autoAt > 0 {
                        Section(t("Далее")) {
                            ForEach(rows[..<autoAt]) { row in
                                upcomingRow(upcoming[row.offset], entry: row, automatic: engine.autoIndices.contains(row.id.trackIndex))
                                    .coverPrefetch(upcoming, from: row.offset)
                            }
                        }
                    }
                    Section {
                        // тумблер как в SoundCloud и в панели «Далее» Windows (general.similar_autoplay); ниже —
                        // похожие автоплея: не твой плейлист, а продолжение после него
                        Toggle(isOn: Binding(get: { settings.bool("general.similar_autoplay") },
                                             set: { settings.set("general.similar_autoplay", $0) })) {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(t("Авто похожие")).font(.system(size: 15, weight: .medium))
                                Text(t("После очереди играют похожие треки")).font(.system(size: 12)).foregroundStyle(Theme.textSecondary)
                            }
                        }
                        .tint(Theme.accent)
                        .listRowBackground(Color.clear)
                        if !panel.choosing {
                            ForEach(rows[autoAt...]) { row in
                                upcomingRow(upcoming[row.offset], entry: row)
                                    .coverPrefetch(upcoming, from: row.offset)
                            }
                        }
                    }
                }
                .listStyle(.plain)
                .scrollContentBackground(.hidden)
                .environment(\.queueTextAccent, textAccent)
                .environment(\.editMode, .constant(panel.choosing ? .active : .inactive))
                .safeAreaInset(edge: .bottom) { editBar }
                .onChange(of: engine.order) { _, _ in
                    panel.savedQueue = nil
                    pruneSelection()
                }
                .onChange(of: engine.pos) { _, _ in pruneSelection() }
                .onChange(of: engine.holdsNextForEdit) { _, _ in pruneSelection() }
                .onChange(of: AccountStore.shared.sessionStamp) { _, _ in
                    panel.pendingUndo = nil
                    panel.showingShelf = false
                    panel.requestedFocus = nil
                    stopChoosing()
                }
                .onAppear {
                    pruneSelection()
                    if panel.requestedFocus == nil { proxy.scrollTo(QueueFocus.current, anchor: .top) }
                }
                .onChange(of: focus) { _, next in panel.lastFocus = next }
                .task(id: panel.requestedFocus) {
                    guard let target = panel.requestedFocus else { return }
                    proxy.scrollTo(target, anchor: target == .current ? .top : .center)
                    guard voiceOver else { panel.requestedFocus = nil; return }
                    await Task.yield()
                    guard !Task.isCancelled, target == panel.requestedFocus else { return }
                    // Пока List прокручивался, следующий трек мог стать текущим
                    // или исчезнуть. Не переводим фокус на его старое место.
                    if case let .row(entry) = target, engine.upcomingOffset(for: entry) == nil {
                        panel.requestedFocus = .current
                        return
                    }
                    focus = target
                    panel.requestedFocus = nil
                }
            }
            .navigationDestination(isPresented: $panel.showingShelf) {
                if let scope = engine.queueShelf {
                    QueueShelfScreen(scope: scope, name: $panel.draftName, editingName: $panel.editingName) { replaced in
                        panel.showingShelf = false
                        if replaced {
                            panel.pendingUndo = nil
                            panel.savedQueue = nil
                            stopChoosing()
                            if voiceOver { panel.requestedFocus = .current }
                        } else {
                            focus = .shelf
                        }
                    }
                }
            }
            .onChange(of: engine.queueShelf) { _, next in if next == nil { panel.showingShelf = false } }
            .navigationTitle(VisualBeta.enabled ? t("Очередь") : engine.contextLabel)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    if !engine.inRoom && (panel.choosing || !engine.upNext.isEmpty) {
                        let label = panel.choosing ? t("Готово") : t("Выбрать треки")
                        Button {
                            if panel.choosing { stopChoosing() } else { panel.choosing = true }
                        } label: {
                            SonarIcon(panel.choosing ? .check : .listCheck, size: 20).foregroundStyle(Theme.text)
                        }
                        .accessibilityLabel(label)
                        .help(label)
                    }
                }
                ToolbarItem(placement: .topBarLeading) {
                    if engine.queueShelf != nil, !panel.choosing {
                        Button {
                            panel.draftName = ""
                            panel.editingName = false
                            panel.showingShelf = true
                        } label: { SonarIcon(.queue, size: 20).foregroundStyle(Theme.text) }
                            .accessibilityLabel(t("Мои очереди"))
                            .accessibilityFocused($focus, equals: .shelf)
                    }
                }
                // ⊕ «Сохранить очередь» (COMMUNITY Э10): слева сверху свободно; вся сессия — сыгранные, текущий, следующие
                ToolbarItem(placement: .topBarLeading) {
                    Button {
                        let id = SaveToMine.saveQueue(engine: engine, router: nil)
                        withAnimation(Motion.spring) { panel.savedQueue = id }
                        if id != nil { Haptics.success() }
                    } label: {
                        SonarIcon(panel.savedQueue == nil ? .addCircle : .check, size: 20).foregroundStyle(Theme.text)
                    }
                    // одна очередь — одно сохранение за открытие шторки (двойной тап не плодит копии)
                    .disabled(engine.tracks.isEmpty || panel.savedQueue != nil)
                    .accessibilityLabel(t("Сохранить очередь"))
                }
                ToolbarItem(placement: .topBarTrailing) {
                    Button { engine.toggleShuffle() } label: {
                        PlayerToggleIcon(icon: .shuffle, active: engine.shuffle, stateKey: "\(engine.shuffle)", size: 20)
                    }
                    .accessibilityLabel(t("Перемешивание"))
                    .accessibilityValue(RepeatUI.value(of: t(RepeatUI.shuffleKey(engine.shuffle))))
                }
            }
        }
    }

    @ViewBuilder private func rangeAction(_ entry: QueueUpcomingSelection, in rows: [QueueUpcomingSelection]) -> some View {
        if let start = panel.rangeStart, start != entry {
            Button(t("Выбрать до этого трека")) {
                let live = engine.upNext.indices.compactMap { engine.upcomingSelection(at: $0) }
                guard rows == live, panel.rangeStart == start,
                      let range = QueueGroupDrag.range(in: rows, from: start, through: entry),
                      range.isSubset(of: editable) else { return }
                panel.selected.formUnion(range)
                if voiceOver { panel.requestedFocus = .row(entry) }
            }
        }
    }

    private var editable: Set<QueueUpcomingSelection> {
        Set(engine.upNext.indices.dropFirst(engine.holdsNextForEdit ? 1 : 0).compactMap { engine.upcomingSelection(at: $0) })
    }

    private func pruneSelection() {
        guard panel.choosing else { return }
        let live = editable
        panel.selected.formIntersection(live)
        if let start = panel.rangeStart, !live.contains(start) { panel.rangeStart = nil }
        if live.isEmpty { stopChoosing() }
    }

    private func stopChoosing() {
        panel.choosing = false
        panel.selected = []
        panel.rangeStart = nil
        panel.clearSelection = []
        panel.confirmingClear = false
    }

    private func apply(_ group: Set<QueueUpcomingSelection>, _ action: QueueBatchEdit.Action) {
        guard let edit = engine.editUpcoming(group, action: action) else { return }
        panel.pendingUndo = edit
        stopChoosing()
        restoreFocus(edit, moved: group)
    }

    private func ordinal(_ offset: Int) -> String {
        t("{n} из {total}", ["n": String(offset + 1), "total": String(engine.order.count - engine.pos - 1)])
    }

    @ViewBuilder private func rowActions(_ entry: QueueUpcomingSelection?, offset: Int) -> some View {
        let first = engine.holdsNextForEdit ? 1 : 0
        if let entry, !engine.inRoom, !engine.playbackBlocked, offset >= first {
            if engine.canPlanQueue {
                if offset > first { Button(t("Следующим")) { schedule(entry, at: .next) } }
                if engine.plan(.album, moving: entry) != nil {
                    Button(t("После этого альбома")) { schedule(entry, at: .album) }
                }
                if engine.plan(.manual, moving: entry) != nil {
                    Button(t("После ручных")) { schedule(entry, at: .manual) }
                }
                pinAction([entry])
            }
            if offset > first { Button(t("Выше")) { editRow(entry, step: -1) } }
            if offset + 1 < engine.order.count - engine.pos - 1 {
                Button(t("Ниже")) { editRow(entry, step: 1) }
            }
            Button(t("Убрать из очереди"), role: .destructive) { editRow(entry, step: nil) }
        }
    }

    private func schedule(_ entry: QueueUpcomingSelection, at placement: QueuePlan.Placement) {
        guard let edit = engine.schedule(entry, at: placement) else { return }
        panel.pendingUndo = edit
        if voiceOver { panel.requestedFocus = .row(entry) }
    }

    @ViewBuilder private func pinAction(_ entries: Set<QueueUpcomingSelection>) -> some View {
        if !entries.isEmpty && engine.canPlanQueue {
            let pinned = entries.allSatisfy { engine.queueMarks.pinned.contains($0.trackIndex) }
            Button(pinned ? t("Снять закрепление треков") : t("Закрепить перед перемешиванием")) {
                engine.pinQueue(entries, on: !pinned)
                panel.pendingUndo = nil
                stopChoosing()
                if voiceOver, let first = entries.min(by: {
                    (engine.upcomingOffset(for: $0) ?? .max) < (engine.upcomingOffset(for: $1) ?? .max)
                }) { panel.requestedFocus = .row(first) }
            }
        }
    }

    @ViewBuilder private func plannedRow(_ track: Track, entry: QueueUpcomingSelection?, offset: Int, automatic: Bool) -> some View {
        if let entry, engine.queueMarks.pinned.contains(entry.trackIndex) {
            HStack(spacing: Sp.s2) {
                VStack {
                    SonarIcon(.pin, size: 14)
                    Text(String(offset + 1)).sonarFont(.meta)
                }.foregroundStyle(textAccent).accessibilityLabel(t("Закреплённые треки"))
                row(track, automatic: automatic)
            }
        } else {
            row(track, automatic: automatic)
        }
    }

    private func editRow(_ entry: QueueUpcomingSelection, step: Int?) {
        guard let offset = engine.upcomingOffset(for: entry) else { return }
        let action: QueueBatchEdit.Action
        if let step {
            guard let move = VoiceOverEditing.step(offset: offset, direction: step, order: engine.order,
                                                  pos: engine.pos, hold: engine.holdsNextForEdit) else { return }
            action = move
        } else {
            action = .remove
        }
        guard let edit = engine.editUpcoming([entry], action: action) else { return }
        panel.pendingUndo = edit
        pruneSelection()
        restoreFocus(edit, moved: [entry])
        Haptics.select()
    }

    private func restoreFocus(_ edit: QueueBatchEdit, moved: Set<QueueUpcomingSelection>) {
        guard voiceOver else { return }
        let focused: Int? = if case let .row(entry) = focus { entry?.trackIndex } else { nil }
        let ids = Set(moved.map(\.trackIndex))
        let target: Int?
        if edit.deleted.isEmpty {
            target = focused.flatMap { ids.contains($0) ? $0 : nil } ?? edit.original.first(where: ids.contains)
        } else {
            target = VoiceOverEditing.afterRemoval(edit.original, removing: edit.deleted, focused: focused)
        }
        if let target, let at = edit.updated.firstIndex(of: target),
           let next = engine.upcomingSelection(at: at - engine.pos - 1) {
            panel.requestedFocus = .row(next)
        } else {
            panel.requestedFocus = .current
        }
    }

    @ViewBuilder private var editBar: some View {
        if panel.choosing {
            HStack(spacing: Sp.s3) {
                Button(panel.selected == editable ? t("Снять выбор") : t("Выбрать все")) {
                    panel.selected = panel.selected == editable ? [] : editable
                    panel.rangeStart = nil
                }
                Spacer()
                Text(String(panel.selected.count)).monospacedDigit()
                Menu {
                    pinAction(panel.selected)
                    if panel.selected.count == 1, let entry = panel.selected.first, engine.canPlanQueue {
                        if engine.plan(.album, moving: entry) != nil {
                            Button(t("После этого альбома")) { schedule(entry, at: .album); stopChoosing() }
                        }
                        if engine.plan(.manual, moving: entry) != nil {
                            Button(t("После ручных")) { schedule(entry, at: .manual); stopChoosing() }
                        }
                    }
                    Button(t("Следующими")) { apply(panel.selected, .first) }.disabled(panel.selected.isEmpty)
                    Button(t("В конец очереди")) { apply(panel.selected, .last) }.disabled(panel.selected.isEmpty)
                    if !panel.selected.isEmpty && panel.selected != editable {
                        Button(t("Убрать из очереди"), role: .destructive) { apply(panel.selected, .remove) }
                    }
                    Button(t("Очистить очередь"), role: .destructive) {
                        panel.clearSelection = editable
                        panel.confirmingClear = true
                    }
                } label: {
                    SonarIcon(.more, size: 20).frame(width: Ctl.m, height: Ctl.m)
                }
                .accessibilityLabel(t("Очередь"))
            }
            .confirmationDialog(t("Очистить очередь?"), isPresented: $panel.confirmingClear, titleVisibility: .visible) {
                Button(t("Очистить очередь"), role: .destructive) { apply(panel.clearSelection, .remove) }
                Button(t("Отмена"), role: .cancel) {}
            }
            .padding(.horizontal, Sp.s4)
            .background(.regularMaterial)
        } else if let edit = panel.pendingUndo, edit.queue == engine.roomQueueGeneration {
            HStack {
                Text(t("Очередь изменена")).sonarFont(.small)
                Spacer()
                Button(t("Отменить")) {
                    panel.pendingUndo = nil
                    engine.undoUpcoming(edit)
                }
            }
            .padding(Sp.s4)
            .background(.regularMaterial)
        }
    }

    /// Черта «отсюда пошли похожие» в сыгранном: не от твоего плейлиста, а от автоплея.
    private var autoLine: some View {
        Text(t("Пошли похожие"))
            .font(.system(size: 12))
            .foregroundStyle(Theme.textSecondary)
            .listRowBackground(Color.clear)
    }

    private func automatic(at position: Int) -> Bool {
        engine.order.indices.contains(position) && engine.autoIndices.contains(engine.order[position])
    }

    private func upcomingRow(_ track: Track, entry: QueueUpcomingSelection.Row, automatic: Bool = false) -> some View {
        let selection = entry.id, offset = entry.offset
        return Button {
            guard let live = engine.upcomingOffset(for: selection) else { return }
            engine.jump(toUpcoming: live)
        } label: { plannedRow(track, entry: selection, offset: offset, automatic: automatic) }
        .buttonStyle(.plain)
        .contextMenu { rowActions(selection, offset: offset) }
        .trackSwipe(.queue, track: track, handle: { action in
            guard let live = engine.upcomingOffset(for: selection) else { return }
            swiped(action, track: track, offset: live)
        })
        .disabled(engine.inRoom || engine.playbackBlocked || (offset == 0 && engine.protectingPartyNext))
        .accessibilityValue(ordinal(offset))
        .accessibilityActions { rowActions(selection, offset: offset) }
        .accessibilityFocused($focus, equals: .row(selection))
        .id(QueueFocus.row(selection))
        .listRowInsets(trackInsets)
    }

    /// Жест по строке «Далее»: в очереди «следующим» и «в конец» переставляют трек, «удалить» — убирает.
    private func swiped(_ action: GestureAction, track: Track, offset: Int) {
        let change: QueueBatchEdit.Action, text: String
        switch action {
        case .delete:
            change = .remove
            text = t("Убрано {tracks}", ["tracks": "«\(track.title)»"])
        case .play_next:
            change = .first
            text = engine.repeatHint ?? "\(t("Следующим")) · \(track.title)"
        case .enqueue:
            change = .last
            text = "\(t("В конец очереди")) · \(track.title)"
        default:
            GestureRunner.perform(action, track: track)
            return
        }
        guard let entry = engine.upcomingSelection(at: offset),
              let edit = withAnimation(Motion.spring, { engine.editUpcoming([entry], action: change) }) else { return }
        panel.pendingUndo = edit
        engine.message = text
        restoreFocus(edit, moved: [entry])
        Haptics.tap()
    }

    private var trackInsets: EdgeInsets? {
        largeType ? TrackLine.insets : nil
    }

    private func row(_ track: Track, playing: Bool = false, automatic: Bool = false,
                     history: QueueHistoryStyle = .none) -> some View {
        QueueTrackRow(track: track, extended: QueueView.current(settings) == .extended,
                      current: playing, running: playing && engine.isPlaying, largeType: largeType,
                      automatic: automatic, history: history)
    }
}

/// В обеих композициях название занимает до двух строк. Размер считается от
/// окна плеера, чтобы изменение обложки не запускало новый расчёт шрифта.
struct PlayerTrackTitle: View {
    let title: String
    let align: TextAlignment
    let color: Color
    let largeType: Bool
    let compact: Bool

    /// Межстрочие названия: нужная строка 30 минус естественная высота шрифта. Строка системного шрифта 26 bold ≈ 31,
    /// то есть разница отрицательная, а отрицательный интервал SwiftUI не применяет — поэтому `max(0, …)`: строки идут
    /// с естественным шагом ≈ 31 вместо 30 (разница около 1 pt).
    private static var titleLineSpacing: CGFloat {
        let m = PlayerMetrics.Title.self
        return max(0, m.titleLine - UIFont.systemFont(ofSize: m.titleFont, weight: .bold).lineHeight)
    }

    var body: some View {
        let m = PlayerMetrics.Title.self
        Text(title)
            .font(largeType ? (compact ? Font.title : .largeTitle).weight(.heavy) : .system(size: m.titleFont, weight: .bold))
            .lineSpacing(Self.titleLineSpacing)
            .foregroundStyle(color)
            .multilineTextAlignment(align)
            .lineLimit(VisualBeta.enabled && !compact ? 3 : m.titleMaxLines)
            .truncationMode(.tail)
            .fixedSize(horizontal: false, vertical: true)
            .textSelection(.enabled)
    }
}

// Одна поправка на весь список. Вне очереди используются штатные цвета.
private extension EnvironmentValues {
    @Entry var queueTextAccent: Color? = nil
}

struct QueueTrackRow: View {
    let track: Track
    let extended: Bool
    let current: Bool
    let running: Bool
    let largeType: Bool
    var automatic = false
    var history: QueueHistoryStyle = .none
    @Environment(\.dynamicTypeSize) private var textSize
    @Environment(\.queueTextAccent) private var textAccent

    private var titleColor: Color {
        if current { return textAccent ?? Theme.accent }
        if history == .unavailable { return Theme.textSecondary }
        return Theme.text.opacity(history.titleOpacity)
    }

    var body: some View {
        let readable = VisualBeta.enabled || largeType || textSize > .xLarge
        let cover = largeType || VisualBeta.enabled ? TrackLine.cover : 42
        HStack(alignment: textSize.isAccessibilitySize ? .top : .center, spacing: TrackLine.gap(dense: largeType)) {
            if extended {
                CoverImage(url: track.coverURL, cornerRadius: TrackLine.coverRadius).frame(width: cover, height: cover)
                    .opacity(history.coverOpacity)
                    .transition(.scale(scale: 0.6).combined(with: .opacity))
            } else if current {
                EqualizerBars(playing: running, color: Theme.accent)
                    .frame(width: TrackLine.actionIcon)
            }
            VStack(alignment: .leading, spacing: 2) {
                Text(track.title)
                    .font(VisualBeta.enabled && !largeType ? .body.weight(.medium) : (readable ? .headline : .system(size: 15, weight: .medium)))
                    .foregroundStyle(titleColor)
                    .lineLimit(TrackLine.lines(for: textSize))
                // Перемешивание и «Следующим» могут разорвать хвост рекомендаций.
                // Для таких строк и истории показываем причину прямо в строке.
                if automatic {
                    Text(t("Авто похожие"))
                        .sonarFont(.meta, weight: .semibold)
                        .foregroundStyle(textAccent ?? Theme.accent)
                }
                Text(track.artist)
                    .font(readable ? .subheadline : .system(size: 13))
                    .foregroundStyle(Theme.textSecondary)
                    .lineLimit(TrackLine.lines(for: textSize))
            }
            .fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: largeType ? 0 : nil)
        }
        .padding(.vertical, extended || largeType ? 0 : 2)
        .frame(minHeight: largeType ? Ctl.l : TrackLine.touch)
        .listRowBackground(TrackLine.surface)
        .contentShape(Rectangle())
        .animation(Motion.spring, value: extended)
    }
}

/// Ширина по содержимому, но не больше `limit` и не больше предложенной: короткое название — по себе, длинное — с
/// многоточием, а время рядом не сжимается (FIXES Э5б §1.6).
private struct CappedWidth: Layout {
    let limit: CGFloat

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        guard let view = subviews.first else { return .zero }
        let ideal = view.sizeThatFits(.unspecified)
        let width = min(ideal.width, limit, proposal.width ?? .infinity)
        return CGSize(width: width, height: view.sizeThatFits(ProposedViewSize(width: width, height: nil)).height)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        subviews.first?.place(at: bounds.origin, anchor: .topLeading,
                              proposal: ProposedViewSize(width: bounds.width, height: bounds.height))
    }
}

// Локализованное представление прогноза принадлежит экрану плеера.
extension QueueTime {
    @MainActor
    func label(at position: Double) -> String {
        switch self {
        case .unbounded: return t("Без ограничения по времени")
        case .unknown: return t("Длительность очереди неизвестна")
        case let .estimate(seconds, rate):
            guard let s = Int(exactly: ceil(max(0, seconds - max(0, position) / rate))) else {
                return t("Длительность очереди неизвестна")
            }
            let time = s >= 3600 ? String(format: "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
                                  : String(format: "%d:%02d", s / 60, s % 60)
            return t("В очереди ≈ {time}", ["time": time])
        }
    }
}

private struct VisualSystemVolume: UIViewRepresentable {
    let tint: UIColor

    func makeUIView(context: Context) -> MPVolumeView {
        let control = MPVolumeView(frame: .zero)
        control.showsRouteButton = false
        control.setContentHuggingPriority(.defaultLow, for: .horizontal)
        control.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        return control
    }

    func updateUIView(_ view: MPVolumeView, context: Context) {
        view.tintColor = tint
    }
}
