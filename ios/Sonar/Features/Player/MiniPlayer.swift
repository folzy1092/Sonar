import SwiftUI

/// Вся капсула — одна страница: обложка, подписи, кнопки и ее собственный фон.
struct MiniPlayer: View {
    var compact = false
    let open: @MainActor () -> Void
    @Environment(PlaybackEngine.self) private var engine
    @Environment(SettingsStore.self) private var settings
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.coverTransit) private var transit
    @Environment(\.dynamicTypeSize) private var textSize
    @State private var intent = SwipeIntent.undecided
    @GestureState private var touching = false
    @State private var frozen: Snapshot?
    @State private var shift: CGFloat = 0
    @State private var settling = false
    @State private var ignoreUntilLift = false
    @State private var generation = 0
    @State private var showSpeed = false

    private struct Page: Identifiable {
        let id: String
        let track: Track
        let slot: Int
    }
    private struct Snapshot {
        let position: Int
        let readout: MiniReadout
        let pages: [Page] // сначала текущая; порядок/дубли не меняются, пока едет лента
        let left: GestureAction
        let right: GestureAction

        func neighbor(_ direction: SwipeDirection) -> Page? {
            pages.first { $0.slot == CoverCarousel.slot(direction) }
        }
    }

    var body: some View {
        if RemoteControl.shared.isActive {
            RemoteMiniPlayer(compact: compact, open: open)
                .background(MiniPlayerSurface(height: compact ? BottomChrome.circle : BottomChrome.miniHeight))
                .transition(.opacity)
        } else if let track = engine.current {
            GeometryReader { geo in
                let width = geo.size.width
                let height = geo.size.height
                let idle = Page(id: track.ref, track: track, slot: 0)
                let pages = reduceMotion ? [idle] : (frozen?.pages ?? [idle])
                ZStack(alignment: .leading) {
                    ForEach(pages) { page in
                        MiniTrackCard(track: page.track, compact: compact, live: frozen == nil,
                                      captured: page.slot == 0 ? frozen?.readout : nil,
                                      open: open, showSpeed: $showSpeed)
                            .frame(width: width, height: height)
                            .allowsHitTesting(frozen == nil && page.slot == 0)
                            .accessibilityHidden(page.slot != 0)
                            .offset(x: CGFloat(page.slot) * CoverCarousel.step(width: width))
                    }
                }
                .offset(x: reduceMotion ? 0 : shift)
                .frame(width: width, height: height, alignment: .leading)
                .clipped()
                .contentShape(Rectangle())
                .gesture(pan(width: width))
                .onChange(of: touching) { _, down in
                    guard !down else { transit?.cancel(); return }
                    intent = .undecided
                    let token = generation
                    Task { @MainActor in
                        await Task.yield()
                        guard token == generation, !touching else { return }
                        ignoreUntilLift = false
                        if !settling, frozen != nil { finish(at: 0) }
                    }
                }
                .onChange(of: textSize) { _, _ in interrupt() }
                .onChange(of: width) { _, _ in interrupt() }
                .onChange(of: engine.pos) { _, _ in queueChanged() }
                .onChange(of: track.ref) { _, _ in queueChanged() }
                .onDisappear { intent = .undecided; reset() }
            }
            .onAppear { Haptics.preparePlayer() }
            .sheet(isPresented: $showSpeed) {
                SpeedSheet()
                    .presentationDetents([.height(PlayerMetrics.Sheets.speedHeight), .large])
                    .presentationBackground(.ultraThinMaterial)
            }
        }
    }

    private func snapshot(_ track: Track) -> Snapshot {
        let left = Gestures.action(settings, .mini, .left)
        let right = Gestures.action(settings, .mini, .right)
        var pages = [Page(id: track.ref, track: track, slot: 0)]
        for (direction, action) in [(SwipeDirection.left, left), (.right, right)] {
            if let neighbor = engine.neighbor(for: action) {
                let slot = CoverCarousel.slot(direction)
                let id = CoverCarousel.pageID(neighbor.ref, slot: slot, taken: pages.map(\.id))
                pages.append(Page(id: id, track: neighbor, slot: slot))
            }
        }
        return Snapshot(position: engine.pos, readout: MiniReadout(track, engine, settings), pages: pages, left: left, right: right)
    }

    private func pan(width: CGFloat) -> some Gesture {
        DragGesture(minimumDistance: 10, coordinateSpace: .global)
            .updating($touching) { _, state, _ in state = true }
            .onChanged { value in
                let dx = value.translation.width
                intent.begin(x: value.startLocation.x, dx: dx, dy: value.translation.height,
                             horizontal: true, vertical: false)
                guard intent == .carousel, !ignoreUntilLift, width > 0, let current = engine.current else { return }
                if settling { reset() } // новый жест не ждет окончания предыдущей анимации
                let frame: Snapshot
                if let captured = frozen { frame = captured } else {
                    frame = snapshot(current)
                    generation &+= 1
                    frozen = frame
                }
                guard !reduceMotion else { return }
                let free = frame.neighbor(dx < 0 ? .left : .right) != nil
                shift = MiniPageMotion.offset(dx: dx, width: width, free: free)
            }
            .onEnded { value in
                defer { intent = .undecided; ignoreUntilLift = false }
                guard intent == .carousel, !ignoreUntilLift, !settling, let frame = frozen else { return }
                let dx = value.translation.width
                guard frame.position == engine.pos, frame.pages[0].track.ref == engine.current?.ref,
                      abs(dx) > abs(value.translation.height),
                      let direction = CoverSwipe.direction(dx: dx, predicted: value.predictedEndTranslation.width, width: width)
                else { finish(at: 0); return }
                let action = direction == .left ? frame.left : frame.right
                if let neighbor = frame.neighbor(direction), engine.neighbor(for: action)?.ref == neighbor.track.ref {
                    settling = true
                    Haptics.trackStep(at: engine.pos) { engine.swipe(to: action) } // звук переключается один раз, не после анимации
                    finish(at: -CGFloat(neighbor.slot) * CoverCarousel.step(width: width))
                } else {
                    if action == .like { GestureRunner.perform(action, track: frame.pages[0].track) }
                    finish(at: 0)
                }
            }
    }

    private func queueChanged() {
        // Во время отпускания страницы уже заморожены. Завершение всегда открывает реальный текущий трек.
        guard let frame = frozen, !settling,
              engine.pos != frame.position || engine.current?.ref != frame.pages[0].track.ref else { return }
        interrupt()
    }

    private func interrupt() {
        let held = touching
        reset()
        ignoreUntilLift = held
    }

    private func finish(at target: CGFloat) {
        guard !reduceMotion, shift != target else { reset(); return }
        settling = true
        let token = generation
        withAnimation(.easeOut(duration: 0.20), completionCriteria: .removed) {
            shift = target
        } completion: {
            guard generation == token else { return }
            reset()
        }
    }

    private func reset() {
        var transaction = Transaction(animation: nil)
        transaction.disablesAnimations = true
        withTransaction(transaction) {
            generation &+= 1
            frozen = nil
            shift = 0
            settling = false
            ignoreUntilLift = false
        }
    }
}

/// Значения исходной карточки на момент касания: прогресс и подпись не перескакивают
/// на начало новой песни, даже когда звук уже переключился, а старая капсула еще уезжает.
private struct MiniReadout {
    let fraction: Double
    let artist: String
    let nextTitle: String?
    let sound: [String]?
    let loading: Bool
    let playing: Bool
    let instant: Date

    @MainActor init(_ track: Track, _ engine: PlaybackEngine, _ settings: SettingsStore) {
        instant = Date()
        fraction = engine.duration > 0 ? min(1, max(0, engine.position / engine.duration)) : 0
        let name = ReuploadStore.shared.artistLine(for: track)
        artist = engine.playsFrom(for: track).map { "\(name) · \($0)" } ?? name
        nextTitle = settings.bool("queue.preview") && engine.duration > 0 && engine.position > 0
            && engine.duration - engine.position <= PlayerMetrics.Title.previewSeconds ? Self.nextInQueue(engine)?.title : nil
        sound = engine.ownSoundParts
        loading = engine.isLoading
        playing = engine.transportPlaying
    }

    /// Очередь может содержать тысячи песен. Для подписи нужен только один индекс, не массив upNext.
    @MainActor static func nextInQueue(_ engine: PlaybackEngine) -> Track? {
        let next = engine.pos + 1
        guard engine.order.indices.contains(next) else { return nil }
        let index = engine.order[next]
        guard engine.tracks.indices.contains(index) else { return nil }
        return engine.tracks[index]
    }
}

private struct MiniTrackCard: View {
    /// Полоска прогресса «Линия внизу»: толщина и отступ от нижнего края капсулы.
    static let lineHeight: CGFloat = 2.5
    static let lineBottom: CGFloat = 5

    let track: Track
    let compact: Bool
    let live: Bool
    let captured: MiniReadout?
    let open: @MainActor () -> Void
    @Binding var showSpeed: Bool
    @Environment(PlaybackEngine.self) private var engine
    @Environment(LibraryStore.self) private var library
    @Environment(SettingsStore.self) private var settings
    /// Кегли строки (IOS_COMPACT Э4): название 15 semibold, исполнитель 13 — у текущего и у соседей одинаковые.
    static let titleFont = Font.system(size: 15, weight: .semibold)
    static let artistFont = Font.system(size: 13)
    /// Вид (Профиль → Мини-плеер): фон, прогресс, обложка, скругление.
    private var style: MiniStyle { MiniStyle.current(settings) }
    private var indicators: Set<ProgressIndicator> { style.progress }

    /// «Дальше»: последние 10 секунд трека, если в очереди есть следующий.
    private var nextTitle: String? {
        if let captured { return captured.nextTitle }
        guard live, settings.bool("queue.preview"), engine.duration > 0, engine.position > 0,
              engine.duration - engine.position <= PlayerMetrics.Title.previewSeconds else { return nil }
        return MiniReadout.nextInQueue(engine)?.title
    }

    private var progress: Double {
        if let captured { return captured.fraction }
        return live && engine.duration > 0 ? min(1, max(0, engine.position / engine.duration)) : 0
    }

    var body: some View {
        // Значки 22 pt, область нажатия 44 pt. Сокращаем промежутки вместо сжатия названия.
        HStack(spacing: compact ? Sp.s1 : 6) {
            strip(track, current: live || captured != nil)
                .frame(maxWidth: .infinity, alignment: .leading)
            if !compact {
                Button {
                    withAnimation(Motion.spring) { library.toggleLike(track) }
                } label: {
                    SonarIcon(.heart, filled: library.isLiked(track), size: 22)
                        .foregroundStyle(library.isLiked(track) ? Theme.accent : Theme.text)
                        .scaleEffect(library.isLiked(track) ? 1.06 : 1)
                        .frame(width: 44, height: 44)
                        .contentShape(Rectangle())
                }
                .buttonStyle(PressableStyle(scale: 0.82))
                .transition(.scale(scale: 0.4).combined(with: .opacity))
                .accessibilityLabel(library.isLiked(track) ? t("Убрать из Любимых") : t("В Любимые"))
            }
            Button {
                engine.toggle()
            } label: {
                SonarIcon((captured?.playing ?? engine.transportPlaying) ? .pause : .play, filled: true, size: 22)
                    .foregroundStyle(Theme.text)
                    .contentTransition(.opacity)
                    .frame(width: 44, height: 44)
                    .contentShape(Rectangle())
            }
            .buttonStyle(PressableStyle(scale: 0.82))
            .accessibilityLabel(engine.transportPlaying ? t("Пауза") : t("Играть"))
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
        .background(MiniPlayerSurface(height: compact ? BottomChrome.circle : BottomChrome.miniHeight, pageTrack: track))
        .contentShape(Rectangle())
        .onTapGesture(perform: open)
    }

    /// Исполнитель текущего трека; у трека Spotify — ещё «· играет с SoundCloud».
    private func artistLine(_ track: Track) -> String {
        if let captured { return captured.artist }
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
                          loading: captured?.loading ?? (live && engine.isLoading))
                    .coverDestination(.mini, ref: live ? track.ref : nil, radius: style.cover == .circle ? 20 : 8,
                                      inset: indicators.contains(.ring) ? 4.5 : 0)
            } else {
                Color.clear.frame(width: 6, height: 1)
            }
            VStack(alignment: .leading, spacing: 1) {
                HStack(spacing: 6) {
                    if current {
                        MarqueeText(text: ReuploadStore.shared.title(for: track), font: Self.titleFont, color: Theme.text, pausedAt: captured?.instant)
                    } else {
                        // сосед за краем: бегущая строка ему не нужна — без своего покадрового таймера
                        Text(ReuploadStore.shared.title(for: track))
                            .font(Self.titleFont)
                            .foregroundStyle(Theme.text)
                            .lineLimit(1)
                    }
                    if current, let parts = (live ? engine.ownSoundParts : captured?.sound) {
                        // в капсуле тесно — без слов «Свой звук», только что отличается (полностью — в плеере)
                        OwnSoundChip(parts: parts, short: true) { showSpeed = true }
                    }
                }
                Group {
                    if current, let next = nextTitle {
                        MarqueeText(text: "\(t("Дальше")) · \(next)", font: .system(size: 13, weight: .medium), color: Theme.accent, pausedAt: captured?.instant)
                            .id("next-\(next)")
                    } else if current {
                        MarqueeText(text: artistLine(track), font: Self.artistFont, color: Theme.textSecondary, pausedAt: captured?.instant)
                            .id("artist")
                    } else {
                        Text(artistLine(track))
                            .font(Self.artistFont)
                            .foregroundStyle(Theme.textSecondary)
                            .lineLimit(1)
                    }
                }
            }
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
