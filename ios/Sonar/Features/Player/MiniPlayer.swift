import SwiftUI

/// Мини-плеер (`IMG_6768`): капсула в цвет обложки — обложка кружком в кольце прогресса (`IMG` 09:53), название и исполнитель, лайк,
/// пауза. Свёрнутая панель (`IMG_6769`): уже, без лайка, название бежит строкой. Тап — полный плеер,
/// свайп вбок — действие из Профиль → Жесты → Мини-плеер (по умолчанию следующий / предыдущий). За 10 с до
/// конца вместо исполнителя — «Дальше · …» (`queue.preview`). Форма и размер задаёт `BottomChrome`.
struct MiniPlayer: View {
    /// Полоска прогресса «Линия внизу»: толщина и отступ от нижнего края капсулы.
    static let lineHeight: CGFloat = 2.5
    static let lineBottom: CGFloat = 5

    var compact = false
    let open: @MainActor () -> Void
    @Environment(PlaybackEngine.self) private var engine
    @Environment(LibraryStore.self) private var library
    @Environment(SettingsStore.self) private var settings
    /// Карусель (COMMUNITY Э9): обложка с названием едут строкой за пальцем, соседний трек — следом.
    @State private var shift: CGFloat = 0
    /// Палец на капсуле. GestureState сам гаснет, даже если жест прервали (смена трека, прокрутка) — тогда
    /// застрявший сдвиг возвращаем сами (раньше содержимое уезжало мимо капсулы).
    @GestureState private var dragging = false
    /// Отпустили и карусель доезжает — «прерванный жест» её не трогает.
    @State private var settling = false
    /// Ширина полосы карусели (обложка + название).
    @State private var stripWidth: CGFloat = 0
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    /// Тап по плашке «Свой звук» — лист скорости с этим треком.
    @State private var showSpeed = false

    /// Вид (Профиль → Мини-плеер): фон, прогресс, обложка, скругление.
    private var style: MiniStyle { MiniStyle.current(settings) }
    private var indicators: Set<ProgressIndicator> { style.progress }

    /// «Дальше»: последние 10 секунд трека, если в очереди есть следующий.
    private var previewNext: Track? {
        guard settings.bool("queue.preview"), engine.duration > 0, engine.position > 0,
              engine.duration - engine.position <= 10 else { return nil }
        return engine.upNext.first
    }

    private var progress: Double {
        engine.duration > 0 ? min(1, max(0, engine.position / engine.duration)) : 0
    }

    var body: some View {
        // пульт: играет ПК — мини-плеер показывает его («Играет на …»)
        if RemoteControl.shared.isActive {
            RemoteMiniPlayer(compact: compact, open: open)
                .transition(.opacity)
        } else {
            localBody
        }
    }

    @ViewBuilder
    private var localBody: some View {
        if let track = engine.current {
            // компактный вид (IOS_COMPACT Э4): обложка 40, название 15 semibold, исполнитель 13, ♥ и ⏯ по 40
            HStack(spacing: compact ? Sp.s2 : 10) {
                carousel(current: track)
                    .overlay(alignment: .leading) {
                        // эхо от обложки при смене трека (Эхо, IOS_LOOK_R6): над каруселью, а не в строке — карусель режет
                        // всё, что вышло за полосу, а у соседних страниц эха быть не должно. Обложки нет — нет и эха.
                        if style.cover != .hidden {
                            Color.clear
                                .frame(width: 40, height: 40)
                                .echoPulse(on: track.ref, enabled: settings.bool(LookKey.animations), clip: 6)
                        }
                    }
                if !compact {
                    Button {
                        withAnimation(Motion.spring) { library.toggleLike(track) }
                    } label: {
                        SonarIcon(.heart, filled: library.isLiked(track), size: 22)
                            .foregroundStyle(library.isLiked(track) ? Theme.accent : Theme.text)
                            .scaleEffect(library.isLiked(track) ? 1.06 : 1)
                            .frame(width: 40, height: 40)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(PressableStyle(scale: 0.82))
                    .transition(.scale(scale: 0.4).combined(with: .opacity))
                    .accessibilityLabel(library.isLiked(track) ? t("Убрать из Любимых") : t("В Любимые"))
                }
                Button {
                    engine.toggle()
                } label: {
                    SonarIcon(engine.isPlaying ? .pause : .play, filled: true, size: 22)
                        .foregroundStyle(Theme.text)
                        .contentTransition(.opacity)
                        .frame(width: 40, height: 40)
                        .contentShape(Rectangle())
                }
                .buttonStyle(PressableStyle(scale: 0.82))
                .accessibilityLabel(engine.isPlaying ? t("Пауза") : t("Играть"))
            }
            .padding(.leading, style.cover == .hidden ? Sp.s3 : (compact ? 6 : Sp.s2))
            .padding(.trailing, compact ? Sp.s1 : 6)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .background(alignment: .leading) {
                // «Заливка фона»: пройденная часть капсулы светлее
                if indicators.contains(.fill) {
                    GeometryReader { proxy in
                        Rectangle()
                            .fill(Theme.text.opacity(0.12))
                            .frame(width: proxy.size.width * progress)
                            .animation(.linear(duration: 0.25), value: progress)
                    }
                    .clipShape(RoundedRectangle(cornerRadius: style.corners.radius(height: compact ? BottomChrome.circle : BottomChrome.miniHeight), style: .continuous))
                    .transition(.opacity)
                }
            }
            .overlay(alignment: .bottom) {
                // «Линия внизу»: полоска внутри капсулы — от краёв не ближе радиуса скругления, чтобы не лежала на
                // нижней рамке (FIXES Э5б §3.3); концы скруглены, под ней — тихая дорожка
                if indicators.contains(.line) {
                    let radius = style.corners.radius(height: compact ? BottomChrome.circle : BottomChrome.miniHeight)
                    GeometryReader { proxy in
                        ZStack(alignment: .leading) {
                            Capsule().fill(Theme.text.opacity(0.12))
                            Capsule()
                                .fill(Theme.accent)
                                .frame(width: max(Self.lineHeight, proxy.size.width * progress))
                                .animation(.linear(duration: 0.25), value: progress)
                        }
                    }
                    .frame(height: Self.lineHeight)
                    // начинается там же, где название, а не под обложкой (владелец 2026-12-07: полоса под обложкой
                    // смотрится ужасно); справа — от скругления
                    .padding(.leading, lineLeading(radius: radius))
                    .padding(.trailing, max(radius, Sp.s4))
                    .padding(.bottom, Self.lineBottom)
                    .transition(.opacity)
                }
            }
            .animation(Motion.spring, value: style)
            .clipShape(RoundedRectangle(cornerRadius: style.corners.radius(height: compact ? BottomChrome.circle : BottomChrome.miniHeight), style: .continuous))
            .contentShape(Rectangle())
            .onTapGesture(perform: open)
            .sheet(isPresented: $showSpeed) {
                SpeedSheet()
                    .presentationDetents([.height(settings.bool("player.sleep_button") ? 700 : 600), .large])
                    .presentationBackground(.ultraThinMaterial)
            }
            .gesture(
                DragGesture(minimumDistance: 20)
                    .updating($dragging) { _, state, _ in state = true }
                    .onChanged { value in
                        let dx = value.translation.width
                        guard abs(dx) > abs(value.translation.height) else { return }
                        settling = false
                        let direction: SwipeDirection = dx < 0 ? .left : .right
                        shift = CoverCarousel.offset(dx: dx, width: stripWidth, free: carouselFree(direction))
                    }
                    .onEnded { value in
                        released(dx: value.translation.width, dy: value.translation.height,
                                 predicted: value.predictedEndTranslation.width, velocity: value.velocity.width, track: track)
                    }
            )
            .onChange(of: dragging) { _, now in
                guard !now else { return }
                // жест прервали без onEnded — следующий проход: если никто не повёз карусель, вернуть на место
                Task {
                    guard !settling, shift != 0 else { return }
                    withAnimation(Motion.spring) { shift = 0 }
                }
            }
            .animation(Motion.spring, value: track.ref)
            .animation(Motion.spring, value: library.isLiked(track))
        }
    }
}

// MARK: - Карусель мини-плеера (COMMUNITY Э9 п.3)

extension MiniPlayer {
    /// Кегли строки (IOS_COMPACT Э4): название 15 semibold, исполнитель 13 — у текущего и у соседей одинаковые.
    static let titleFont = Font.system(size: 15, weight: .semibold)
    static let artistFont = Font.system(size: 13)
    /// Страница карусели: id — ref трека (при смене трека вид соседа становится текущим, а не строится заново).
    struct StripPage: Identifiable {
        /// Обычно — ref (вид соседа становится текущим без перестройки); тот же трек соседом — ref + место
        /// (`CoverCarousel.pageID`).
        let id: String
        let track: Track
        /// −1 — слева, 0 — текущий, 1 — справа.
        let slot: Int
    }

    /// Текущий трек и соседи по сторонам (куда уйдёт свайп по `Gestures`). «Меньше движения» — без соседей.
    func pages(current: Track) -> [StripPage] {
        var pages = [StripPage(id: current.ref, track: current, slot: 0)]
        guard !reduceMotion else { return pages }
        for direction in [SwipeDirection.left, .right] {
            guard let track = engine.neighbor(for: Gestures.action(settings, .mini, direction)) else { continue }
            let slot = CoverCarousel.slot(direction)
            pages.append(StripPage(id: CoverCarousel.pageID(track.ref, slot: slot, taken: pages.map(\.id)), track: track, slot: slot))
        }
        return pages
    }

    /// В эту сторону карусель едет свободно: жест — смена трека и сосед есть.
    func carouselFree(_ direction: SwipeDirection) -> Bool {
        engine.neighbor(for: Gestures.action(settings, .mini, direction)) != nil
    }

    /// Обложка и название — строкой; соседние строки — на шаг левее / правее, за краем полосы не видны.
    func carousel(current: Track) -> some View {
        let step = CoverCarousel.step(width: stripWidth)
        return ZStack(alignment: .leading) {
            ForEach(pages(current: current)) { page in
                strip(page.track, current: page.slot == 0)
                    .offset(x: reduceMotion ? 0 : shift + CGFloat(Double(page.slot) * step))
                    .transition(.opacity)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .clipped()
        .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { stripWidth = $0 }
    }

    /// Исполнитель текущего трека; у трека Spotify — ещё «· играет с SoundCloud».
    private func artistLine(_ track: Track) -> String {
        let artist = ReuploadStore.shared.artistLine(for: track)
        guard let from = engine.playsFrom(for: track) else { return artist }
        return "\(artist) · \(from)"
    }

    /// Левый край линии прогресса: край колонки названия (поле капсулы + обложка 40 + шаг строки); без обложки — от скругления.
    private func lineLeading(radius: CGFloat) -> CGFloat {
        guard style.cover != .hidden else { return max(radius, Sp.s4) }
        return (compact ? 6 : Sp.s2) + 40 + (compact ? Sp.s2 : 10)
    }

    /// Строка трека: обложка в кольце и название с исполнителем. Прогресс, «Свой звук» и «Дальше» — только у текущего.
    func strip(_ track: Track, current: Bool) -> some View {
        HStack(spacing: compact ? Sp.s2 : 10) {
            if style.cover != .hidden {
                CoverRing(url: track.coverURL, progress: current ? progress : 0, side: 40,
                          ring: indicators.contains(.ring), round: style.cover == .circle,
                          loading: current && engine.isLoading)
            } else {
                Color.clear.frame(width: 6, height: 1)
            }
            VStack(alignment: .leading, spacing: 1) {
                HStack(spacing: 6) {
                    if current {
                        MarqueeText(text: ReuploadStore.shared.title(for: track), font: Self.titleFont, color: Theme.text)
                    } else {
                        // сосед за краем: бегущая строка ему не нужна — без своего покадрового таймера
                        Text(track.title)
                            .font(Self.titleFont)
                            .foregroundStyle(Theme.text)
                            .lineLimit(1)
                    }
                    if current, let parts = engine.ownSoundParts {
                        // в капсуле тесно — без слов «Свой звук», только что отличается (полностью — в плеере)
                        OwnSoundChip(parts: parts, short: true) { showSpeed = true }
                    }
                }
                .animation(Motion.spring, value: engine.ownSoundParts)
                Group {
                    if current, let next = previewNext {
                        MarqueeText(text: "\(t("Дальше")) · \(next.title)", font: .system(size: 13, weight: .medium), color: Theme.accent)
                            .id("next-\(next.ref)")
                    } else if current {
                        MarqueeText(text: artistLine(track), font: Self.artistFont, color: Theme.textSecondary)
                            .id("artist")
                    } else {
                        Text(track.artist)
                            .font(Self.artistFont)
                            .foregroundStyle(Theme.textSecondary)
                            .lineLimit(1)
                    }
                }
                .transition(.opacity.combined(with: .offset(y: 6)))
            }
            .animation(Motion.spring, value: previewNext?.ref)
        }
    }

    /// Отпустили палец. Засчитано (`CoverSwipe`) и есть сосед — трек меняется сразу, карусель доезжает пружиной со
    /// скоростью пальца; засчитан лайк — лайк и назад; не засчитано — пружиной на место.
    func released(dx: Double, dy: Double, predicted: Double, velocity: Double, track: Track) {
        let direction = abs(dx) > abs(dy) ? CoverSwipe.direction(dx: dx, predicted: predicted, width: stripWidth) : nil
        let action = direction.map { Gestures.action(settings, .mini, $0) } ?? .off
        settling = true
        if let direction, action == .next || action == .previous, engine.neighbor(for: action) != nil {
            Haptics.tap()
            if reduceMotion {
                // без сдвига: перекрёстная смена прозрачности
                shift = 0
                withAnimation(.easeInOut(duration: 0.25)) { engine.swipe(to: action) }
                settling = false
                return
            }
            var still = Transaction()
            still.disablesAnimations = true
            withTransaction(still) {
                shift = CoverCarousel.rebased(shift: shift, direction: direction, width: stripWidth)
                engine.swipe(to: action)
            }
        } else if direction != nil, action == .like {
            GestureRunner.perform(action, track: track)
        }
        let spring = Animation.interpolatingSpring(
            duration: CoverCarousel.duration(velocity: velocity), bounce: 0,
            initialVelocity: CoverCarousel.relativeVelocity(velocity, from: shift, to: 0))
        // следующий проход: смена трека без анимации уже применилась, пружина стартует с места, где стоит строка
        Task {
            withAnimation(spring) { shift = 0 }
            try? await Task.sleep(for: .seconds(CoverCarousel.slowDuration))
            settling = false
        }
    }
}

/// Обложка кружком, вокруг — кольцо прогресса цветом темы по тусклой дорожке; грузится — крутилка.
struct CoverRing: View {
    /// Контур кольца: круг или закруглённый квадрат (начало — сверху по центру у круга).
    private var outline: AnyShape {
        round ? AnyShape(Circle()) : AnyShape(RoundedRectangle(cornerRadius: 8, style: .continuous))
    }

    let url: String?
    let progress: Double
    let side: CGFloat
    /// Кольцо выключено — просто обложка.
    var ring = true
    /// Круг; иначе закруглённый квадрат, и «кольцо» идёт по его краю.
    var round = true
    var loading = false

    var body: some View {
        ZStack {
            if ring {
                outline
                    .stroke(Theme.text.opacity(0.18), lineWidth: 2.5)
                    .transition(.opacity)
                outline
                    .trim(from: 0, to: progress)
                    .stroke(Theme.accent, style: StrokeStyle(lineWidth: 2.5, lineCap: .round))
                    .rotationEffect(.degrees(-90))
                    .animation(.linear(duration: 0.25), value: progress)
                    .transition(.opacity)
            }
            CoverImage(url: url, cornerRadius: round ? side : (ring ? 5 : 8))
                .padding(ring ? 4.5 : 0)
                .overlay {
                    if loading {
                        ProgressView().tint(.white).scaleEffect(0.8)
                    }
                }
        }
        .frame(width: side, height: side)
        .animation(Motion.spring, value: ring)
        .animation(Motion.spring, value: round)
        .accessibilityLabel("Прогресс \(Int(progress * 100)) %")
    }
}
