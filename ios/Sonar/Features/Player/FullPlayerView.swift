import SwiftUI
import UIKit

/// Полный плеер: сверху ⌄ · контекст «❤ Любимые ⤮» · ⋮, обложка на весь
/// фон с затемнением к низу, название и исполнитель (выделяются и копируются), ползунок, время и «Далее»,
/// кнопки в капсуле (повтор · назад · пауза · вперёд · перемешать), снизу лайк и скорость. Свайп вниз
/// закрывает.
///
/// Вид — Профиль → Вид плеера (`player.*`): стиль (большая обложка / квадрат / пластинка), фон, выравнивание
/// названия, ползунок, кнопка «играть», аватарки артистов. Свайп вбок и двойной / тройной тап по обложке —
/// Профиль → Жесты (`gestures.player.*`, `gestures.cover.*`).
struct FullPlayerView: View {
    @Environment(PlaybackEngine.self) private var engine
    @Environment(LibraryStore.self) private var library
    @Environment(SettingsStore.self) private var settings
    /// Плеер закрывает флаг в Router, а не `dismiss` окружения — тот в этом месте не срабатывал (плеер не закрывался).
    @Environment(Router.self) private var router
    /// Карусель обложек (COMMUNITY Э9): сдвиг под пальцем и пружина доезда; соседние обложки — на ±шаг.
    @State private var coverShift: CGFloat = 0
    /// Палец на экране: GestureState сам гаснет и при прерванном жесте (без onEnded) — тогда сдвиг возвращаем сами.
    @GestureState private var dragging = false
    /// Отпустили и карусель доезжает своей пружиной — «прерванный жест» её не перебивает.
    @State private var coverSettling = false
    /// Тап по обложке — пауза: обложка чуть сжимается и возвращается.
    @State private var tapSqueeze = false
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    /// Где обложка — свайп вбок считается, только если начат на ней.
    @State private var coverFrame: CGRect = .zero
    /// Ширина ряда транспорта — из неё шаг между кнопками (`PlayerControlsLayout.transportSpacing`).
    @State private var transportWidth: CGFloat = 0
    /// Размер всего плеера (экран без системных полос) — от него, а не от обложки, считается поле колонки под ней.
    /// Поле от обложки качало раскладку по кругу (уже колонка → название в две строки → ниже обложка → шире поле → …):
    /// плеер вис на открытии, вылеты 0x8BADF00D 2026-12-06/07, сборки 1107 и 1108.
    @State private var playerSize: CGSize = .zero
    /// Большое сердце по двойному тапу.
    @State private var likeBurst = 0
    @State private var burstShown = false
    /// Пластинка: угол, накопленный до последней паузы, и когда снова закрутилась.
    @State private var spinBase: Double = 0
    @State private var spinStart: Date?

    private var style: PlayerStyle { .current(settings) }
    @State private var scrubbing: Double?
    @State private var showQueue = false
    @State private var showSpeed = false
    @State private var showBlend = false
    @State private var dragDown: CGFloat = 0
    /// Текст песни на весь экран (`IMG_6787..6790`); держится между открытиями плеера.
    @AppStorage("player.lyrics_open") private var showLyrics = false
    /// Кнопки спрятаны: текст открыт, экран не трогали ~2,5 с, и сменилась строка.
    @State private var chromeHidden = false
    @State private var lastTouch = Date()
    @State private var showLyricsMenu = false
    /// Карточка строк (PACK_2 §5): выбранные строки ушли в лист.
    @State private var cardItem: LyricCardRequest?
    /// Т зажата — кнопка чуть проседает, как остальные.
    @State private var lyricsPressed = false
    /// ＋ — свои плейлисты Sonar (`AddToPlaylistSheet`).
    @State private var addToPlaylist = false
    /// Меню трека (⋮). Своё: общий лист в RootView не показывается поверх полноэкранного плеера.
    @State private var trackMenu: TrackMenuItem?
    @Environment(ChromeState.self) private var chrome

    private var lyricsStore: LyricsStore { LyricsStore.shared }
    /// «Где играть»: этот iPhone или Sonar на ПК (пульт).
    @State private var showDevices = false

    var body: some View {
        Group {
            if RemoteControl.shared.isActive {
                RemotePlayerView(showDevices: $showDevices)
                    .transition(.opacity)
            } else {
                localPlayer
                    .transition(.opacity)
            }
        }
        .animation(.easeInOut(duration: 0.35), value: RemoteControl.shared.isActive)
        .sheet(isPresented: $showDevices) {
            DevicePickerSheet()
                .presentationDetents([.medium, .large])
                .presentationDragIndicator(.visible)
                .presentationCornerRadius(30)
                .presentationBackground(Theme.background)
        }
    }

    private var localPlayer: some View {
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
                    if showLyrics { lyricsTopBar } else { topBar }
                }
                .highPriorityGesture(closeDrag)
                .opacity(chromeHidden ? 0 : 1)
                .offset(y: chromeHidden ? -16 : 0)
                .allowsHitTesting(!chromeHidden)
                if showLyrics {
                    Spacer(minLength: 20)
                } else {
                    coverArea
                }
                // смена трека — без анимации (IOS_COMPACT Э5): новое название просто встаёт на место
                if let track = engine.current, !showLyrics {
                    titleBlock(track)
                        .padding(.horizontal, belowInset)
                    // строка текста, которая звучит сейчас, — тихо под названием; тап открывает текст (2026-11-30:
                    // «интерфейс голодает»). Пока текст грузится — держит место, чтобы раскладка не прыгала; текста нет
                    // (или он без времени) — схлопывается, без пустоты под плашкой качества (FIXES Э5б §1.2)
                    if peekHolds(track) {
                        lyricPeek(track)
                            .padding(.horizontal, belowInset)
                            .padding(.top, Sp.s1) // тот же шаг, что название → артист → плашка
                            .transition(.opacity)
                    }
                }
                Group {
                    if showLyrics, LyricPick.shared.on {
                        // выбор строк для карточки — вместо кнопок плеера
                        pickBar
                            .padding(.top, 20)
                            .transition(.opacity.combined(with: .move(edge: .bottom)))
                    } else {
                        VStack(spacing: 0) {
                            slider
                                .padding(.top, 20)
                            timeRow
                                .padding(.top, Sp.s2)
                            controls
                                .padding(.top, Sp.s4)
                        }
                        .transition(.opacity)
                    }
                }
                .animation(Motion.spring, value: LyricPick.shared.on)
                // ниже обложки — по краю обложки (FIXES Э5б §1.3), не ближе 28 от края экрана: полоска и «0:00»
                // не уходят под рамку защитного стекла
                .padding(.horizontal, belowInset)
                .opacity(chromeHidden ? 0 : 1)
                .offset(y: chromeHidden ? 24 : 0)
                .allowsHitTesting(!chromeHidden)
            }
            .padding(.horizontal, 18)
            .padding(.bottom, 10)
            // строка текста схлопывается, когда поиск ничего не нашёл, — плавно, а не рывком
            .animation(Motion.spring, value: engine.current.map(peekHolds) ?? true)
            .zIndex(2)
        }
        .coordinateSpace(.named(Self.space))
        // размер всего плеера не зависит от того, что внутри, — поле колонки от него без обратной связи
        .onGeometryChange(for: CGSize.self) { $0.size } action: { playerSize = $0 }
        .offset(y: max(0, dragDown))
        .gesture(
            // вниз — закрыть; вбок по обложке — жест из настроек (следующий / предыдущий / лайк)
            DragGesture(coordinateSpace: .named(Self.space))
                .updating($dragging) { _, state, _ in state = true }
                .onChanged { value in
                    let dx = value.translation.width, dy = value.translation.height
                    if onCover(value.startLocation), abs(dx) > abs(dy), !showLyrics {
                        // карусель: обложка идёт за пальцем 1:1, с края видна соседняя; соседа нет или жест в эту
                        // сторону не смена трека — тянется с сопротивлением
                        let direction: SwipeDirection = dx < 0 ? .left : .right
                        coverSettling = false
                        coverShift = CoverCarousel.offset(dx: dx, width: coverFrame.width, free: carouselFree(direction))
                        dragDown = 0
                    } else {
                        dragDown = dy
                    }
                }
                .onEnded { value in
                    let dx = value.translation.width, dy = value.translation.height
                    if onCover(value.startLocation), !showLyrics, abs(dx) > abs(dy) {
                        coverReleased(dx: dx, predicted: value.predictedEndTranslation.width, velocity: value.velocity.width)
                        withAnimation(Motion.spring) { dragDown = 0 }
                        return
                    }
                    if dy > 140, abs(dy) > abs(dx) {
                        close()
                    }
                    // не дотянули — обложка возвращается пружиной (единственная анимация здесь)
                    withAnimation(Motion.spring) {
                        dragDown = 0
                        coverShift = 0
                    }
                },
            // в тексте вертикальный жест — прокрутка строк, закрывать плеер нельзя
            including: showLyrics ? .subviews : .all
        )
        .onChange(of: dragging) { _, now in
            guard !now else { return }
            // жест прервали без onEnded (смена трека, системный жест) — следующий проход: никто не повёз — на место
            Task {
                guard !coverSettling, coverShift != 0 || dragDown != 0 else { return }
                withAnimation(Motion.spring) {
                    coverShift = 0
                    dragDown = 0
                }
            }
        }
        .animation(.easeInOut(duration: 0.45), value: showLyrics)
        .animation(.easeInOut(duration: 0.6), value: chromeHidden)
        .task(id: engine.current?.ref) {
            if let track = engine.current { await lyricsStore.load(for: track) }
            // следующий в очереди — заранее, чтобы текст открывался сразу
            if let next = engine.upNext.first { await lyricsStore.preload(next) }
        }
        .onChange(of: lyricsStore.translationMessage) { _, message in
            if let message {
                engine.message = t(message)
                lyricsStore.translationMessage = nil
            }
        }
        .onChange(of: showLyrics) { _, open in
            if !open {
                chromeHidden = false
                LyricPick.shared.cancel()
            }
            lastTouch = Date()
        }
        // другой трек — выбранные строки уже не его
        .onChange(of: engine.current?.ref) { _, _ in LyricPick.shared.cancel() }
        .onDisappear { LyricPick.shared.cancel() }
        // простой ~2,5 с в тексте — по таймеру, а не только по смене строки: в проигрыше и у текста
        // без времени строки не меняются
        .task(id: showLyrics) {
            guard showLyrics else { return }
            while !Task.isCancelled {
                try? await Task.sleep(for: .milliseconds(500))
                idleCheck()
            }
        }
        .statusBarHidden(showLyrics && chromeHidden)
        .persistentSystemOverlays(showLyrics && chromeHidden ? .hidden : .automatic)
        .sheet(isPresented: $showLyricsMenu) {
            if let track = engine.current {
                LyricsMenuSheet(track: track, onCard: startPick)
                    .presentationDetents([.height(530)])
                    .presentationDragIndicator(.visible)
                    .presentationCornerRadius(30)
                    .presentationBackground(Theme.background)
            }
        }
        .sheet(item: $cardItem) { request in
            LyricCardSheet(request: request)
                .presentationDetents([.large])
                .presentationDragIndicator(.visible)
                .presentationCornerRadius(30)
                .presentationBackground(Theme.background)
        }
        .sheet(item: $trackMenu) { item in
            TrackSheet(item: item)
                .presentationDetents([.fraction(0.86), .large])
                .presentationDragIndicator(.hidden)
                .presentationCornerRadius(30)
                .presentationBackground(Theme.background)
        }
        .sheet(isPresented: $addToPlaylist) {
            if let track = engine.current {
                AddToPlaylistSheet(tracks: [track]) { message in
                    addToPlaylist = false
                    // тост Router рисуется под fullScreenCover — поверх плеера показывает только свой
                    engine.message = message
                }
                .presentationDetents([.medium, .large])
                .presentationDragIndicator(.visible)
                .presentationCornerRadius(30)
                .presentationBackground(Theme.background)
            }
        }
        .sheet(isPresented: $showQueue) {
            QueueSheet()
                .presentationDetents([.large])
                .presentationBackground(.ultraThinMaterial)
        }
        .sheet(isPresented: $showBlend) {
            BlendSheet()
                .presentationDetents([.fraction(0.8), .large])
                .presentationBackground(.ultraThinMaterial)
        }
        .sheet(isPresented: $showSpeed) {
            SpeedSheet()
                // тон, реверб и «Для этого трека» — выше; таймер сна по настройке `player.sleep_button` — ещё выше
                .presentationDetents([.height(settings.bool("player.sleep_button") ? 700 : 600), .large])
                .presentationBackground(.ultraThinMaterial)
        }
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

    // MARK: - Обложка: стили, жесты

    nonisolated private static let space = "player"
    /// Всё ниже обложки — не ближе 28 от края экрана (поля плеера 18 + 10).
    private static let belowCoverInset: CGFloat = 10

    /// Поле колонки под обложкой: тот же край, что у картинки (FIXES Э5б §1.3) — название, полоса, время и капсулы
    /// одной колонкой. Обложка ужата высотой экрана — колонка уже, но не уже кнопок (`PlayerControlsLayout`).
    private var belowInset: CGFloat {
        guard !showLyrics, playerSize.width > 0 else { return Self.belowCoverInset }
        let area = CGSize(width: playerSize.width - 36, height: max(0, playerSize.height - Self.belowCoverReserve))
        return CoverColumn.inset(area: area, style: style, minimum: Self.belowCoverInset,
                                 narrowest: PlayerControlsLayout.regular.columnMinimumWidth)
    }
    /// Сколько по высоте занимает всё, кроме обложки (шапка, название, строка текста, полоса, кнопки) — оценка с запасом
    /// вниз: на больших iPhone обложка упирается в ширину, и поле = край картинки; на маленьких колонка чуть уже.
    private static let belowCoverReserve: CGFloat = 340

    /// Градусов в секунду: оборот за 24 с — спокойно, как на ПК (`Player.svelte` `vinyl-spin`).
    private static let spinSpeed = 15.0

    private func onCover(_ point: CGPoint) -> Bool {
        coverFrame.insetBy(dx: -8, dy: -8).contains(point)
    }

    // MARK: - Карусель обложек (COMMUNITY Э9 п.3)

    /// Страница карусели: id — ref трека, чтобы при смене трека вид соседа становился текущим, а не грузился заново.
    private struct CoverPage: Identifiable {
        /// Обычно — ref (при смене трека вид соседа становится текущим и не грузит обложку заново); тот же трек
        /// соседом (дубль в очереди, повтор из двух) — ref + место, отдельная страница без прыжка.
        let id: String
        let url: String?
        /// −1 — слева, 0 — текущая, 1 — справа.
        let slot: Int
    }

    /// Текущая обложка и соседи по сторонам (куда уйдёт свайп по `Gestures`). «Меньше движения» — без соседей.
    private var coverPages: [CoverPage] {
        guard let current = engine.current else { return [] }
        var pages = [CoverPage(id: current.ref, url: current.coverURL, slot: 0)]
        guard !reduceMotion else { return pages }
        for direction in [SwipeDirection.left, .right] {
            guard let track = engine.neighbor(for: Gestures.action(settings, .player, direction)) else { continue }
            let slot = CoverCarousel.slot(direction)
            let id = CoverCarousel.pageID(track.ref, slot: slot, taken: pages.map(\.id))
            pages.append(CoverPage(id: id, url: track.coverURL, slot: slot))
        }
        return pages
    }

    /// В эту сторону карусель едет свободно: жест — смена трека и сосед есть.
    private func carouselFree(_ direction: SwipeDirection) -> Bool {
        engine.neighbor(for: Gestures.action(settings, .player, direction)) != nil
    }

    /// Обложки каруселью: каждая — на своём шаге от текущей.
    private func carousel<Page: View>(@ViewBuilder _ page: @escaping (CoverPage) -> Page) -> some View {
        let step = CoverCarousel.step(width: coverFrame.width)
        return ZStack {
            ForEach(coverPages) { item in
                page(item)
                    .offset(x: reduceMotion ? 0 : coverShift + CGFloat(Double(item.slot) * step))
                    .transition(.opacity)
            }
        }
    }

    /// Отпустили палец на обложке. Засчитано и есть сосед — трек меняется сразу, а карусель доезжает пружиной со
    /// скоростью пальца; засчитан лайк — лайк и назад; не засчитано — пружиной на место.
    private func coverReleased(dx: Double, predicted: Double, velocity: Double) {
        coverSettling = true
        let width = coverFrame.width
        let direction = CoverSwipe.direction(dx: dx, predicted: predicted, width: width)
        let action = direction.map { Gestures.action(settings, .player, $0) } ?? .off
        if let direction, (action == .next || action == .previous), engine.neighbor(for: action) != nil {
            Haptics.tap()
            if reduceMotion {
                // без сдвига: перекрёстная смена прозрачности
                coverShift = 0
                withAnimation(.easeInOut(duration: 0.25)) { engine.swipe(to: action) }
                coverSettling = false
                return
            }
            // трек — сразу (звук не ждёт анимации); сосед стал текущим там же, где стоял, — без рывка
            var still = Transaction()
            still.disablesAnimations = true
            withTransaction(still) {
                coverShift = CoverCarousel.rebased(shift: coverShift, direction: direction, width: width)
                engine.swipe(to: action)
            }
            settleCover(velocity: velocity)
            return
        }
        if direction != nil, action == .like { GestureRunner.perform(action, track: engine.current) }
        settleCover(velocity: velocity)
    }

    /// Карусель доезжает до 0 пружиной: скорость пальца подхватывается, быстрый бросок — короче.
    private func settleCover(velocity: Double) {
        let spring = Animation.interpolatingSpring(
            duration: CoverCarousel.duration(velocity: velocity), bounce: 0,
            initialVelocity: CoverCarousel.relativeVelocity(velocity, from: coverShift, to: 0))
        // следующий проход: смена трека без анимации уже применилась, пружина стартует с места, где стоит обложка
        Task { @MainActor in
            withAnimation(spring) { coverShift = 0 }
            try? await Task.sleep(for: .seconds(CoverCarousel.slowDuration))
            coverSettling = false
        }
    }

    /// Между шапкой и названием: у «Большого» — прозрачная область поверх обложки-фона, у «Обычного» —
    /// квадрат, у «Пластинки» — круглая вращающаяся обложка. Тапы — из настроек жестов.
    private var coverArea: some View {
        Group {
            switch style {
            case .large:
                Color.clear
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
            case .standard:
                // смена трека кнопкой — без «отскока» и затухания (IOS_COMPACT Э5); свайпом — карусель (Э9)
                carousel { page in
                    CoverImage(url: page.url, cornerRadius: 22)
                        .aspectRatio(1, contentMode: .fit)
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
        .contentShape(Rectangle())
        .scaleEffect(tapSqueeze ? CoverTapFeedback.scale : 1)
        .gesture(coverTaps)
        .overlay { likeBurstView }
        .onGeometryChange(for: CGRect.self) { $0.frame(in: .named(Self.space)) } action: { coverFrame = $0 }
    }

    /// «Пластинка»: просто круглая обложка во всю площадь, медленно вращается, пока играет — без диска,
    /// бороздок и иглы (владелец 2026-11-22: «не в буквальном смысле»; как на ПК).
    private var vinyl: some View {
        TimelineView(.animation(minimumInterval: 1 / 60, paused: !engine.isPlaying)) { context in
            let angle = spinBase + (spinStart.map { context.date.timeIntervalSince($0) } ?? 0) * Self.spinSpeed
            GeometryReader { proxy in
                let side = min(proxy.size.width, proxy.size.height)
                // соседи в карусели вращаются вместе с текущей — при смене трека пластинка не дёргается
                carousel { page in
                    CoverImage(url: page.url, cornerRadius: side / 2)
                        .frame(width: side, height: side)
                        .clipShape(Circle())
                        .rotationEffect(.degrees(angle))
                        .shadow(color: .black.opacity(0.45), radius: 24, y: 12)
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            }
            .aspectRatio(1, contentMode: .fit)
        }
    }

    /// Одиночный тап — пауза / играть (COMMUNITY Э9 п.2); двойной / тройной — из `gestures.cover.*`. Каждый
    /// следующий ждёт, не окажется ли тап частью более длинного: тройной выключен — двойной без ожидания,
    /// оба выключены — одиночный сразу.
    private var coverTaps: AnyGesture<Void> {
        let double = Gestures.action(settings, .double_tap)
        let triple = Gestures.action(settings, .triple_tap)
        let single = TapGesture().onEnded { coverToggle() }
        let doubleTap = TapGesture(count: 2).onEnded { coverTapped(double) }
        if triple != .off {
            return AnyGesture(
                TapGesture(count: 3).onEnded { coverTapped(triple) }
                    .exclusively(before: doubleTap)
                    .exclusively(before: single)
                    .map { _ in () }
            )
        }
        if double != .off {
            return AnyGesture(doubleTap.exclusively(before: single).map { _ in () })
        }
        return AnyGesture(single)
    }

    /// Тап по обложке: пауза / играть и короткая отдача — сжатие и возврат (≈150 мс); «Меньше движения» — без сжатия.
    private func coverToggle() {
        guard engine.current != nil else { return }
        engine.toggle()
        guard !reduceMotion else { return }
        withAnimation(.easeOut(duration: CoverTapFeedback.pressDuration)) { tapSqueeze = true }
        Task {
            try? await Task.sleep(for: .seconds(CoverTapFeedback.pressDuration))
            withAnimation(.easeOut(duration: CoverTapFeedback.releaseDuration)) { tapSqueeze = false }
        }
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
                    CoverImage(url: engine.current?.coverURL, cornerRadius: 0)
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
                CoverImage(url: engine.current?.coverURL, cornerRadius: 0)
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
                        topInset: 110,
                        bottomInset: chromeHidden ? 120 : 250,
                        onSeek: { engine.seek(to: $0) },
                        onTouch: touched,
                        onLineChange: { _ in lineChanged() }
                    )
                    .id(track.ref)
                } else if lyricsStore.loading {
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
                    LinearGradient(colors: [.black, .clear], startPoint: .top, endPoint: .bottom)
                        .frame(height: Self.lyricsFadeBottom)
                }
            }
            .contentShape(Rectangle())
            .onTapGesture { touched() }
            .onLongPressGesture(minimumDuration: 0.45) {
                guard !LyricPick.shared.on else { return }
                Haptics.hold()
                showLyricsMenu = true
            }
        }
    }

    /// Высота затухания текста под шапкой (шапка — 52 pt).
    private static let lyricsFade: CGFloat = 110

    /// Высота затухания текста у нижнего края слоя: перекрывает нижнюю безопасную зону (≈ 34 pt), чтобы строка не рубилась.
    private static let lyricsFadeBottom: CGFloat = 90

    /// Шапка в тексте: ⌄ · капсула с треком (тап — обратно к обложке) · ⋮ (меню текста).
    private var lyricsTopBar: some View {
        HStack(spacing: 10) {
            Button { close() } label: {
                SonarIcon(.chevronDown, size: 28)
                    .foregroundStyle(Theme.text)
                    .frame(width: 44, height: 44)
                    // без формы кнопка ловит тап только по линиям стрелки, а мимо — полоса «смахнуть вниз» под шапкой
                    .contentShape(Rectangle())
            }
            .buttonStyle(PressableStyle(scale: 0.88))
            Button { showLyrics = false } label: {
                HStack(spacing: 10) {
                    // капсула высотой 52 с полями 6: круг 40 идёт по её дуге (раньше квадрат 38 со скруглением 9 в углы не попадал)
                    CoverImage(url: engine.current?.coverURL, cornerRadius: 20)
                        .frame(width: 40, height: 40)
                    VStack(alignment: .leading, spacing: 1) {
                        Text(engine.current.map { ReuploadStore.shared.title(for: $0) } ?? "")
                            .font(.system(size: 16, weight: .semibold))
                            .foregroundStyle(Theme.text)
                            .lineLimit(1)
                        (engine.current.map { ReuploadStore.shared.artistText(for: $0) } ?? Text(""))
                            .font(.system(size: 13))
                            .foregroundStyle(Theme.textSecondary)
                            .lineLimit(1)
                    }
                    Spacer(minLength: 0)
                }
                .padding(.leading, 6)
                .padding(.trailing, 14)
                .frame(height: 52)
                .background(.ultraThinMaterial, in: Capsule())
            }
            .buttonStyle(PressableStyle())
            .accessibilityLabel("Вернуться к обложке")
            translateButton
            // ⋮ — то же меню трека, что и без текста; меню текста — зажать текст или кнопку T
            Button {
                touched()
                if let track = engine.current { trackMenu = TrackMenuItem(track: track) }
            } label: {
                SonarIcon(.more, size: 26)
                    .foregroundStyle(Theme.text)
                    .frame(width: 44, height: 44)
                    .overlay(alignment: .topTrailing) { downloadMark(engine.current?.ref) }
                    .contentShape(Rectangle())
            }
            .buttonStyle(PressableStyle(scale: 0.88))
            .accessibilityLabel(menuLabel(engine.current?.ref))
        }
        // промежутки между кнопками тоже шапка: тап — показать кнопки, а не перемотать строку под ней
        .contentShape(Rectangle())
        .onTapGesture { touched() }
    }

    /// Перевод текста на язык интерфейса — на виду в шапке (раньше был только в меню текста по долгому
    /// нажатию, и его никто не находил). Включён — подсвечен и держится для следующих треков.
    private var translateButton: some View {
        let on = lyricsStore.translationLanguage != nil
        return Button {
            touched()
            Haptics.tap()
            if on { lyricsStore.clearTranslation() } else { Task { await lyricsStore.translate(to: currentLang().rawValue) } }
        } label: {
            ZStack {
                if lyricsStore.translating {
                    ProgressView().tint(Theme.text).transition(.opacity)
                } else {
                    SonarIcon(.translate, size: 23)
                        .foregroundStyle(on ? Theme.accentInk : Theme.text)
                        .transition(.opacity)
                }
            }
            .frame(width: 44, height: 44)
            .background(on ? AnyShapeStyle(Theme.accent) : AnyShapeStyle(.ultraThinMaterial), in: Circle())
            .contentShape(Circle())
            .animation(Motion.spring, value: on)
            .animation(Motion.spring, value: lyricsStore.translating)
        }
        .buttonStyle(PressableStyle(scale: 0.88))
        .accessibilityLabel(t(on ? "Без перевода" : "Перевести"))
    }

    /// Касание экрана — кнопки возвращаются, отсчёт простоя сначала.
    private func touched() {
        lastTouch = Date()
        if chromeHidden { chromeHidden = false }
    }

    /// Новая строка: если ~2,5 с не трогали и музыка играет — кнопки плавно уходят.
    private func lineChanged() {
        idleCheck()
    }

    /// Простой в тексте: ~2,5 с без касаний, музыка играет, никаких листов и жестов — прячем всё, кроме текста.
    private func idleCheck() {
        guard showLyrics, !chromeHidden, engine.isPlaying, !showLyricsMenu, trackMenu == nil, !showQueue,
              !addToPlaylist, !showSpeed, !showBlend, !showDevices, dragDown == 0, scrubbing == nil,
              !LyricPick.shared.on, cardItem == nil else { return }
        if Date().timeIntervalSince(lastTouch) > 2.5 { chromeHidden = true }
    }

    // MARK: - Карточка строк

    /// Из меню текста: меню закрывается, кнопки возвращаются, тап по строке теперь её отмечает.
    private func startPick() {
        showLyricsMenu = false
        chromeHidden = false
        lastTouch = Date()
        LyricPick.shared.start()
    }

    private func makeCard() {
        guard let track = engine.current, let lyrics = lyricsStore.lyrics, lyricsStore.trackRef == track.ref else { return }
        let lines = LyricPick.shared.texts(in: lyrics.lines)
        guard !lines.isEmpty else { return }
        LyricPick.shared.cancel()
        cardItem = LyricCardRequest(lines: lines, track: track)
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
            .onChanged { value in
                let dy = value.translation.height
                if dy > 0, dy > abs(value.translation.width) { dragDown = dy }
            }
            .onEnded { value in
                let dy = value.translation.height
                if dy > 0, dy > abs(value.translation.width), dy > 120 || value.predictedEndTranslation.height > 320 {
                    close()
                }
                withAnimation(Motion.spring) { dragDown = 0 }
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
                // фон «Большой» и есть обложка: при свайпе едет чуть-чуть, а смена трека — сразу, без затухания (Э5)
                .offset(x: coverShift * 0.2)
                .id(engine.current?.ref)
            ZStack {
                Color.black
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

    private var topBar: some View {
        HStack {
            Button { close() } label: {
                SonarIcon(.chevronDown, size: 28)
                    .foregroundStyle(Theme.text)
                    .frame(width: 44, height: 44)
                    // без формы кнопка ловит тап только по линиям стрелки, а мимо — полоса «смахнуть вниз» под шапкой
                    .contentShape(Rectangle())
            }
            .buttonStyle(PressableStyle(scale: 0.88))
            Spacer()
            // чип: откуда играет («Любимые», «Sonar Mix», плейлист, альбом, артист) и ⌄; тап — очередь на текущем
            Button { showQueue = true } label: {
                HStack(spacing: 6) {
                    SonarIcon(PlayerContextIcon.of(context: engine.contextTitle, isWave: engine.isWave), filled: true, size: 14)
                    Text(engine.contextLabel)
                        .sonarFont(.small, weight: .semibold)
                        .lineLimit(1)
                    SonarIcon(.chevronDown, size: 12)
                        .foregroundStyle(Theme.textSecondary)
                    if engine.shuffle {
                        SonarIcon(.shuffle, size: 12)
                            .foregroundStyle(Theme.accentInk)
                            .frame(width: 20, height: 20)
                            .background(Theme.accent, in: Circle())
                            .transition(.scale.combined(with: .opacity))
                    }
                }
                .foregroundStyle(Theme.text)
                .padding(.horizontal, 14)
                .frame(height: Ctl.s)
                .background(.ultraThinMaterial, in: Capsule())
            }
            .buttonStyle(PressableStyle())
            .animation(Motion.spring, value: engine.shuffle)
            Spacer()
            Button {
                if let track = engine.current { trackMenu = TrackMenuItem(track: track) }
            } label: {
                SonarIcon(.more, size: 26)
                    .foregroundStyle(Theme.text)
                    .frame(width: 44, height: 44)
                    .overlay(alignment: .topTrailing) { downloadMark(engine.current?.ref) }
                    .contentShape(Rectangle())
            }
            .buttonStyle(PressableStyle(scale: 0.88))
            .disabled(engine.current == nil)
            .accessibilityLabel(menuLabel(engine.current?.ref))
        }
    }

    /// Строка артиста — по аватару 20 pt.
    private static let artistRowHeight: CGFloat = 20

    /// Название — 22 bold до двух строк; не влезло — мельче до 18, потом многоточие (IOS_COMPACT Э5).
    private static let titleLines = 2
    private static let titleMinScale: CGFloat = 18 / 22

    private func titleBlock(_ track: Track) -> some View {
        let align = TitleAlign.current(settings)
        let horizontal: HorizontalAlignment = align == .left ? .leading : align == .right ? .trailing : .center
        let frameAlign: Alignment = align == .left ? .leading : align == .right ? .trailing : .center
        let text: TextAlignment = align == .left ? .leading : align == .right ? .trailing : .center
        // название и артист без кнопок рядом (PACK_3 §3): ♥ — в капсуле «трек» под транспортом; выравнивание — `TitleAlign`
        return VStack(alignment: horizontal, spacing: Sp.s1) {
            // С открытым текстом песни блока нет — там своя строка трека
            Text(ReuploadStore.shared.title(for: track))
                .font(.system(size: 22, weight: .bold))
                .foregroundStyle(Theme.text)
                .multilineTextAlignment(text)
                .lineLimit(Self.titleLines)
                .minimumScaleFactor(Self.titleMinScale)
                .textSelection(.enabled)
            artistLink(track)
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
            if let quality = engine.quality {
                Text(quality)
                    .font(.system(size: 11, weight: .semibold))
                    .foregroundStyle(Theme.textSecondary)
                    .padding(.horizontal, 8)
                    .padding(.vertical, 3)
                    .background(Color.white.opacity(0.1), in: Capsule())
                    .transition(.opacity)
            }
            if let parts = engine.ownSoundParts {
                OwnSoundChip(parts: parts) { showSpeed = true }
            }
        }
        .frame(maxWidth: .infinity, alignment: frameAlign)
        .animation(Motion.spring, value: engine.quality)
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
            ReuploadStore.shared.artistText(for: track)
                .sonarFont(.body)
                .foregroundStyle(Theme.textSecondary)
                .lineLimit(1)
        }
        // с аватаром и без (перезалив) — одна высота строки, плеер не прыгает (FIXES Э5б §1.7)
        .frame(minHeight: Self.artistRowHeight)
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

    private var slider: some View {
        let value = scrubbing ?? engine.position
        let fraction = engine.duration > 0 ? min(1, max(0, value / engine.duration)) : 0
        return PlayerSlider(style: .current(settings), fraction: fraction, playing: engine.isPlaying,
                            seed: engine.current?.ref ?? "", scrubbing: scrubbing != nil,
                            onScrub: { part in withAnimation(Motion.quick) { scrubbing = part * engine.duration } },
                            onCommit: {
                                if let scrubbing { engine.seek(to: scrubbing) }
                                withAnimation(Motion.quick) { scrubbing = nil }
                            })
            .animation(Motion.spring, value: SliderStyle.current(settings))
    }

    private func close() {
        router.playerOpen = false
    }

    private var timeRow: some View {
        HStack(alignment: .firstTextBaseline) {
            Text(Self.time(scrubbing ?? engine.position))
                .layoutPriority(1)
            Spacer()
            if let next = engine.upNext.first {
                // последние 10 с (`queue.preview`) — «Дальше через N с» и подсветка
                let left = engine.duration - (scrubbing ?? engine.position)
                let soon = settings.bool("queue.preview") && engine.duration > 0 && left <= 10 && left > 0
                // тап по «Далее» — очередь (переключить трек — свайпом по обложке или кнопкой ⏭)
                Button { showQueue = true } label: {
                    HStack(spacing: 6) {
                        CoverImage(url: next.coverURL, cornerRadius: 4).frame(width: 20, height: 20)
                        // название — по левому краю, капсула по содержимому до предела (FIXES Э5б §1.6)
                        CappedWidth(limit: Self.upNextTitleMax) {
                            Text(next.title).lineLimit(1)
                        }
                        Text(soon ? t("через {n} с", ["n": "\(Int(left.rounded(.up)))"]) : t("Далее"))
                            .foregroundStyle(soon ? Theme.text : Theme.textSecondary)
                    }
                    .font(.system(size: 13, weight: .medium))
                    .foregroundStyle(Theme.text)
                    .padding(.horizontal, 10)
                    .frame(height: 30)
                    .background(.ultraThinMaterial, in: Capsule())
                    .background(Theme.accent.opacity(soon ? 0.35 : 0), in: Capsule())
                }
                .buttonStyle(PressableStyle())
            }
            Spacer()
            Text(Self.time(engine.duration))
                .layoutPriority(1)
        }
        .sonarFont(.meta, mono: true)
        .foregroundStyle(Theme.textSecondary)
    }

    /// Кнопки (PACK_3 §3): капсула транспорта, под ней «трек» (♥ ＋ ⋯) слева и «экран и звук» (Т ⚙︎ ⇄) справа. В тексте —
    /// то же на тех же местах, только мельче (`PlayerControlsLayout.compact`). Порядок — `PlayerControlsLayout`, общий с ПК.
    private var controls: some View {
        let layout = PlayerControlsLayout.current(lyricsOpen: showLyrics)
        return VStack(spacing: Sp.s3) {
            transport(layout)
                .background { glassCapsule }
                .frame(maxWidth: .infinity)
                .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { transportWidth = $0 }
            HStack(spacing: PlayerControlsLayout.groupGap) {
                if let track = engine.current {
                    controlGroup { trackButtons(track, layout) }
                }
                Spacer(minLength: 0)
                controlGroup { screenButtons(layout) }
            }
        }
        .foregroundStyle(Theme.text)
        .buttonStyle(PressableStyle(scale: 0.88))
    }

    /// Стекло капсул — как у мини-плеера: `Theme.raised` под «Прозрачностью» из настроек вида и тонкая обводка.
    private var glassCapsule: some View {
        GlassFill(shape: Capsule(), tint: Theme.raised)
            .overlay(Capsule().strokeBorder(Theme.line))
    }

    private func controlGroup<Content: View>(@ViewBuilder _ content: () -> Content) -> some View {
        HStack(spacing: 0) { content() }
            .padding(.horizontal, PlayerControlsLayout.groupPadding)
            .background { glassCapsule }
    }

    /// Квадрат кнопки в капсуле-группе.
    private func groupCell(_ layout: PlayerControlsLayout) -> CGSize {
        CGSize(width: layout.groupHeight, height: layout.groupHeight)
    }

    /// ♥ · ＋.
    @ViewBuilder
    private func trackButtons(_ track: Track, _ layout: PlayerControlsLayout) -> some View {
        let cell = groupCell(layout)
        let liked = library.isLiked(track)
        Button { withAnimation(Motion.spring) { library.toggleLike(track) } } label: {
            SonarIcon(.heart, filled: liked, size: layout.groupIcon)
                .foregroundStyle(liked ? Theme.accent : Theme.text)
                .scaleEffect(liked ? 1.08 : 1)
                .frame(width: cell.width, height: cell.height)
                .contentShape(Rectangle())
        }
        .accessibilityLabel(t(liked ? "Убрать из Любимых" : "В Любимые"))
        Button { touched(); addToPlaylist = true } label: {
            SonarIcon(.plus, size: layout.groupIcon)
                .frame(width: cell.width, height: cell.height)
                .contentShape(Rectangle())
        }
        .accessibilityLabel(t("Добавить в плейлист"))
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

    /// Т · ⚙︎ · ⇄ (сведение). Т всегда в правой группе: тап — текст ⇄ обложка, зажать — меню текста; с открытым текстом подсвечена.
    @ViewBuilder
    private func screenButtons(_ layout: PlayerControlsLayout) -> some View {
        let cell = groupCell(layout)
        let hasLyrics = lyricsStore.lyrics != nil && lyricsStore.trackRef == engine.current?.ref
        // текста нет (поиск закончился ничем) — «Т» серая и не открывает пустой экран; «Найти заново» — в меню текста
        // (долгое нажатие), FIXES Э5б §1.5. Пока ищется — обычная, по тапу экран загрузки
        let noLyrics = !showLyrics && !lyricsStore.loading && lyricsStore.failed != nil
            && lyricsStore.trackRef == engine.current?.ref
        SonarIcon(.letterT, size: layout.groupIcon)
            .foregroundStyle(showLyrics ? Theme.accentInk : noLyrics ? Theme.textTertiary : Theme.text)
            .frame(width: cell.width, height: cell.height)
            // круг подсветки с запасом от края капсулы: на 2 pt он сливался с её рамкой и читался овалом
            .background { if showLyrics { Circle().fill(Theme.accent).padding(Sp.s1) } }
            .contentShape(Rectangle())
            .scaleEffect(lyricsPressed ? 0.88 : 1)
            .animation(Motion.spring, value: lyricsPressed)
            .onTapGesture {
                guard !noLyrics else { return }
                Haptics.tap(); touched(); showLyrics.toggle()
            }
            .onLongPressGesture(minimumDuration: 0.45) {
                Haptics.hold()
                touched()
                showLyricsMenu = true
            } onPressingChanged: { lyricsPressed = $0 }
            .accessibilityElement()
            .accessibilityAddTraits(showLyrics ? AccessibilityTraits([.isButton, .isSelected]) : .isButton)
            .accessibilityLabel(t("Текст песни"))
            .accessibilityHint(noLyrics ? t("Текста нет") : "")
            .accessibilityAction(named: t("Меню текста")) { showLyricsMenu = true }
        Button { touched(); showSpeed = true } label: {
            SonarIcon(.sliders, size: layout.groupIcon)
                .foregroundStyle(engine.rate == 1 && engine.sleep == nil ? Theme.text : Theme.accent)
                // включён таймер сна — луна в углу
                .overlay(alignment: .topTrailing) {
                    if engine.sleep != nil {
                        SonarIcon(.moon, filled: true, size: 11)
                            .foregroundStyle(Theme.accent)
                            .offset(x: 7, y: -6)
                            .transition(.scale.combined(with: .opacity))
                    }
                }
                .animation(Motion.spring, value: engine.sleep != nil)
                .frame(width: cell.width, height: cell.height)
                .contentShape(Rectangle())
        }
        .accessibilityLabel(t("Звук"))
        // сведение — правее тона и скорости (владелец 2026-12-07); включено — значок в цвет акцента
        Button { touched(); showBlend = true } label: {
            SonarIcon(.crossfade, size: layout.groupIcon)
                .foregroundStyle(engine.blendOn ? Theme.accent : Theme.text)
                .frame(width: cell.width, height: cell.height)
                // ждёт оценка прошлого перехода — точка тут (раньше была на «⋮» шапки; сама оценка — в листе сведения)
                .overlay(alignment: .topTrailing) {
                    if BlendRatings.shared.ask != nil && BlendRatings.shared.answer == nil {
                        Circle().fill(Theme.accent)
                            .frame(width: 7, height: 7)
                            .padding(9)
                            .transition(.scale.combined(with: .opacity))
                    }
                }
                .contentShape(Rectangle())
        }
        .accessibilityLabel(t("Сведение"))
        .accessibilityValue(engine.rate == 1 ? "" : "\(String(format: "%g", engine.rate))×")
    }

    /// Капсула ⟲ ⏮ ▶ ⏭ ⤮: «Играть» — круг в центре, шаги между кнопками равные (FIXES Э5б §1.4), капсула не шире нужного.
    private func transport(_ layout: PlayerControlsLayout) -> some View {
        let spacing = layout.transportSpacing(width: transportWidth)
        return HStack(spacing: 0) {
            Button { engine.cycleRepeat() } label: {
                PlayerToggleIcon(
                    icon: RepeatUI.icon(engine.repeatMode),
                    active: engine.repeatMode != .off,
                    stateKey: engine.repeatMode.rawValue,
                    size: layout.toggleIcon
                )
                .frame(minWidth: PlayerControlsLayout.toggleHit, minHeight: PlayerControlsLayout.toggleHit)
                .contentShape(Rectangle())
            }
            .accessibilityLabel(t("Повтор"))
            .accessibilityValue(RepeatUI.value(of: t(RepeatUI.labelKey(engine.repeatMode))))
            Color.clear.frame(width: spacing.toggleSkip)
            Button { engine.previous() } label: { skipIcon(.prev, layout) }
            Color.clear.frame(width: spacing.skipPlay)
            Button { engine.toggle() } label: {
                playButton
                    .scaleEffect(layout.playScale)
                    .frame(width: layout.playSide, height: layout.playSide)
            }
            Color.clear.frame(width: spacing.skipPlay)
            Button { engine.next() } label: { skipIcon(.next, layout) }
            Color.clear.frame(width: spacing.toggleSkip)
            Button { engine.toggleShuffle() } label: {
                PlayerToggleIcon(icon: .shuffle, active: engine.shuffle, stateKey: "\(engine.shuffle)",
                                 size: layout.toggleIcon)
                    .frame(minWidth: PlayerControlsLayout.toggleHit, minHeight: PlayerControlsLayout.toggleHit)
                    .contentShape(Rectangle())
            }
            .accessibilityLabel(t("Перемешивание"))
            .accessibilityValue(RepeatUI.value(of: t(RepeatUI.shuffleKey(engine.shuffle))))
        }
        .padding(.horizontal, layout.capsulePadding)
        .frame(height: layout.rowHeight)
    }

    private func skipIcon(_ icon: IconName, _ layout: PlayerControlsLayout) -> some View {
        SonarIcon(icon, filled: true, size: layout.skipIcon)
            .frame(width: layout.skipIcon + PlayerControlsLayout.skipPad,
                   height: layout.skipIcon + PlayerControlsLayout.skipPad)
            .contentShape(Rectangle())
    }

    /// «Играть» в стиле `player.play_button`: круг, квадрат со скруглением или просто значок.
    @ViewBuilder
    private var playButton: some View {
        let icon = SonarIcon(engine.isPlaying ? .pause : .play, filled: true, size: 34).contentTransition(.opacity)
        switch PlayButtonStyle.current(settings) {
        case .circle:
            // компактный вид: белый круг (IOS_COMPACT Э5)
            icon
                .foregroundStyle(Theme.isLight ? Theme.text : Color.black)
                .frame(width: 72, height: 72)
                .background(Theme.isLight ? Color.black.opacity(0.08) : Color.white, in: Circle())
                .shadow(color: .black.opacity(0.25), radius: 12, y: 4)
                .transition(.scale(scale: 0.8).combined(with: .opacity))
        case .square:
            icon
                .foregroundStyle(Theme.accentInk)
                .frame(width: 70, height: 70)
                .background(Theme.accent, in: RoundedRectangle(cornerRadius: 22, style: .continuous))
                .shadow(color: Theme.glow.opacity(0.4), radius: 16, y: 4)
                .transition(.scale(scale: 0.8).combined(with: .opacity))
        case .clean:
            SonarIcon(engine.isPlaying ? .pause : .play, filled: true, size: 46)
                .contentTransition(.opacity)
                .foregroundStyle(Theme.text)
                .frame(width: 72, height: 72)
                .transition(.scale(scale: 0.8).combined(with: .opacity))
        }
    }

    /// Строка под названием: звучащая строка синхронного текста (в проигрыше — ближайшая следующая), иначе пусто.
    private func peekText(_ track: Track) -> String {
        guard let lyrics = lyricsStore.lyrics, lyrics.synced, lyricsStore.trackRef == track.ref else { return "" }
        return LyricsClock.peekLine(lyrics.lines, at: engine.position + lyricsStore.offset(for: track.ref)) ?? ""
    }

    /// Высота строки под названием — постоянная (два ряда), чтобы плеер не прыгал, когда текст появляется.
    private static let peekHeight: CGFloat = 44
    /// Название следующего трека в «Далее» — не шире (`CappedWidth`: короткое — по себе, длинное — с многоточием).
    private static let upNextTitleMax: CGFloat = 140

    /// Держит ли место строка текста: трек ещё не искали или ищут — да; нашёлся текст со временем — да;
    /// не нашёлся или без времени — нет (строка всё равно была бы пустой).
    private func peekHolds(_ track: Track) -> Bool {
        guard lyricsStore.trackRef == track.ref, !lyricsStore.loading else { return true }
        return lyricsStore.lyrics?.synced == true
    }

    private func lyricPeek(_ track: Track) -> some View {
        let text = peekText(track)
        return Text(text)
            .sonarFont(.body, weight: .semibold)
            .foregroundStyle(Theme.textSecondary)
            .lineLimit(2)
            .multilineTextAlignment(.center)
            .frame(maxWidth: .infinity)
            .frame(height: Self.peekHeight)
            .contentTransition(.opacity)
            .animation(.easeInOut(duration: 0.3), value: text)
            .contentShape(Rectangle())
            .onTapGesture { Haptics.tap(); showLyrics = true }
            .accessibilityAddTraits(.isButton)
            .accessibilityHint(t("Текст песни"))
    }

    static func time(_ seconds: Double) -> String {
        let total = Int(max(0, seconds.isFinite ? seconds : 0))
        return String(format: "%d:%02d", total / 60, total % 60)
    }
}

/// Скорость (`photo_30`): крупно 1.0×, кнопки 0.75 · 1 · 1.25 · 1.5 · 2, шаги ползунком, «Запомнить» для трека.
/// Лист скорости: скорость, тон (свой или связанный со скоростью — slowed), реверб, «Для этого трека» и таймер
/// сна. Звук трека запоминается вместе с кривой эквалайзера и едет на все устройства (`TrackSound`).
struct SpeedSheet: View {
    @Environment(PlaybackEngine.self) private var engine
    @Environment(SettingsStore.self) private var settings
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
        return Double(engine.rate)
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
            Text(Self.label(Float(shownRate)))
                .font(.system(size: 54, weight: .heavy).monospacedDigit())
                .foregroundStyle(Theme.text)
                .contentTransition(.numericText(value: shownRate))
                .padding(.top, 22)
            HStack(spacing: 8) {
                ForEach(presets, id: \.self) { value in
                    Button { withAnimation(Motion.spring) { engine.setRate(value) } } label: {
                        Text(String(format: "%g×", value))
                            .font(.system(size: 14, weight: .semibold))
                            .foregroundStyle(engine.rate == value ? Theme.accentInk : Theme.text)
                            .frame(maxWidth: .infinity, minHeight: 38)
                            .background(engine.rate == value ? AnyShapeStyle(Theme.text) : AnyShapeStyle(Color.white.opacity(0.08)), in: Capsule())
                    }
                    .buttonStyle(PressableStyle(scale: 0.92))
                }
            }
            // скорость — «барабан», как на ПК: шаг 0.01, деление каждые 0.05, подпись каждые 0.25
            DrumRuler(value: rateDrag == nil ? shownRate : Double(engine.rate), range: 0.5 ... 2, step: 0.01, medium: 5, major: 25,
                      label: { String(format: "%g×", $0) }, reset: 1,
                      onPreview: { rateDrag = $0 }) { engine.setRate(Float($0)) }
                .accessibilityLabel(t("Скорость"))
            tempoControls
            // таймер сна — только с настройкой `player.sleep_button` (выключили — запущенный отменяется)
            if settings.bool("player.sleep_button") {
                SleepTimerSection()
                    .padding(.top, 4)
            }
        }
        .padding(.horizontal, 18)
        .padding(.bottom, 24)
        .animation(Motion.spring, value: engine.rate)
        .animation(Motion.spring, value: engine.reverb > 0)
        .animation(Motion.spring, value: engine.space)
        .animation(Motion.spring, value: engine.hasTrackSound)
        }
        .scrollIndicators(.hidden)
    }

    /// Сила реверба, к которой он вернётся, когда его снова включат.
    @State private var reverbStrength = 0.35

    /// Тон, связь тона со скоростью, реверб и «Для этого трека» (как меню скорости ПК, `SpeedButton.svelte`).
    @ViewBuilder
    private var tempoControls: some View {
        VStack(spacing: 0) {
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
            toggleRow(t("Пространство ✦"),
                      t("Звук плавно кружит вокруг головы. Чем больше D, тем шире, глубже и живее движение. Лучше в наушниках"),
                      isOn: Binding(get: { engine.space > 0 }, set: { engine.setSpaceOn($0) }))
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
        }
        .buttonStyle(PressableStyle(scale: 0.88))
        .accessibilityLabel(label)
    }

    private func toggleRow(_ title: String, _ subtitle: String, isOn: Binding<Bool>) -> some View {
        Toggle(isOn: Binding(get: { isOn.wrappedValue }, set: { value in
            withAnimation(Motion.spring) { isOn.wrappedValue = value }
            Haptics.select()
        })) {
            VStack(alignment: .leading, spacing: 2) {
                Text(title)
                    .font(.system(size: 16, weight: .medium))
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
struct QueueSheet: View {
    @Environment(PlaybackEngine.self) private var engine
    @Environment(SettingsStore.self) private var settings
    @Environment(Router.self) private var router
    @Environment(ChromeState.self) private var chrome
    @Environment(\.dismiss) private var dismiss
    /// Сохранённая из шторки очередь (COMMUNITY Э10): строка «Очередь сохранена · Открыть» сверху списка.
    @State private var savedQueue: String?

    var body: some View {
        NavigationStack {
            ScrollViewReader { proxy in
                let history = engine.history
                let upcoming = engine.upNext
                // где кончилась твоя очередь и пошли похожие автоплея (в сыгранном и в «Далее»)
                let boundary = engine.current.flatMap { current in
                    Autoplay.playedBoundary(history + [current], auto: engine.autoRefs)
                }
                let autoAt = Autoplay.autoStart(upcoming, auto: engine.autoRefs)
                List {
                    if let savedQueue {
                        Button {
                            // открыть сохранённое: шторку и плеер — закрыть, плейлист — во вкладке
                            dismiss()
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
                                row(track).opacity(0.55)
                            }
                        } header: {
                            Text(t("Ранее"))
                        }
                    }
                    if let current = engine.current {
                        Section("Сейчас играет") {
                            if boundary == history.count { autoLine }
                            row(current, playing: true).id("current")
                        }
                    }
                    if autoAt > 0 {
                        Section("Далее") {
                            ForEach(Array(upcoming[..<autoAt].enumerated()), id: \.offset) { index, track in
                                upcomingRow(track, offset: index)
                                    .coverPrefetch(Array(upcoming), from: index)
                            }
                        }
                    }
                    Section {
                        // тумблер как в SoundCloud и в панели «Далее» Windows (general.similar_autoplay); ниже —
                        // похожие автоплея: не твой плейлист, а продолжение после него
                        Toggle(isOn: Binding(get: { settings.bool("general.similar_autoplay") },
                                             set: { settings.set("general.similar_autoplay", $0) })) {
                            VStack(alignment: .leading, spacing: 2) {
                                Text("Авто похожие").font(.system(size: 15, weight: .medium))
                                Text("Когда очередь кончается, играть похожие").font(.system(size: 12)).foregroundStyle(Theme.textSecondary)
                            }
                        }
                        .tint(Theme.accent)
                        .listRowBackground(Color.clear)
                        ForEach(Array(upcoming[autoAt...].enumerated()), id: \.offset) { index, track in
                            upcomingRow(track, offset: autoAt + index)
                                .coverPrefetch(Array(upcoming), from: autoAt + index)
                        }
                    }
                }
                .listStyle(.plain)
                .scrollContentBackground(.hidden)
                .onAppear { proxy.scrollTo("current", anchor: .top) }
            }
            .navigationTitle(engine.contextLabel)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                // ⊕ «Сохранить очередь» (COMMUNITY Э10): слева сверху свободно; вся сессия — сыгранные, текущий, следующие
                ToolbarItem(placement: .topBarLeading) {
                    Button {
                        let id = SaveToMine.saveQueue(engine: engine, router: nil)
                        withAnimation(Motion.spring) { savedQueue = id }
                        if id != nil { Haptics.success() }
                    } label: {
                        SonarIcon(savedQueue == nil ? .addCircle : .check, size: 20)
                    }
                    // одна очередь — одно сохранение за открытие шторки (двойной тап не плодит копии)
                    .disabled(engine.tracks.isEmpty || savedQueue != nil)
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

    /// Черта «отсюда пошли похожие» в сыгранном: не от твоего плейлиста, а от автоплея.
    private var autoLine: some View {
        Text(t("Пошли похожие"))
            .font(.system(size: 12))
            .foregroundStyle(Theme.textSecondary)
            .listRowBackground(Color.clear)
    }

    private func upcomingRow(_ track: Track, offset: Int) -> some View {
        Button { engine.jump(toUpcoming: offset) } label: { row(track) }
            .buttonStyle(.plain)
            .trackSwipe(.queue, track: track, handle: { action in swiped(action, track: track, offset: offset) })
    }

    /// Жест по строке «Далее»: в очереди «следующим» и «в конец» переставляют трек, «удалить» — убирает.
    private func swiped(_ action: GestureAction, track: Track, offset: Int) {
        switch action {
        case .delete:
            withAnimation(Motion.spring) { engine.removeUpcoming(offset) }
            engine.message = "Убрано из очереди: «\(track.title)»"
        case .play_next:
            withAnimation(Motion.spring) { engine.moveUpcoming(offset, toEnd: false) }
            engine.message = "Следующим: «\(track.title)»"
        case .enqueue:
            withAnimation(Motion.spring) { engine.moveUpcoming(offset, toEnd: true) }
            engine.message = "В конце очереди: «\(track.title)»"
        default:
            GestureRunner.perform(action, track: track)
            return
        }
        Haptics.tap()
    }

    private func row(_ track: Track, playing: Bool = false) -> some View {
        let extended = QueueView.current(settings) == .extended
        return HStack(spacing: 12) {
            if extended {
                CoverImage(url: track.coverURL, cornerRadius: 6).frame(width: 42, height: 42)
                    .transition(.scale(scale: 0.6).combined(with: .opacity))
            } else if playing {
                EqualizerBars(playing: engine.isPlaying, color: Theme.accent)
                    .frame(width: 20)
            }
            VStack(alignment: .leading, spacing: 2) {
                Text(track.title).font(.system(size: 15, weight: .medium)).foregroundStyle(playing ? Theme.accent : Theme.text).lineLimit(1)
                Text(track.artist).font(.system(size: 13)).foregroundStyle(Theme.textSecondary).lineLimit(1)
            }
            Spacer()
        }
        .padding(.vertical, extended ? 0 : 2)
        .listRowBackground(Color.clear)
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
