import SwiftUI
import Observation
import UIKit

/// Вся капсула — одна страница: обложка, подписи, кнопки и ее собственный фон.
struct MiniPlayer: View {
    var compact = false
    var occluded = false
    let open: @MainActor () -> Void
    @Environment(PlaybackEngine.self) private var engine
    @Environment(SettingsStore.self) private var settings
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.coverTransit) private var transit
    @Environment(\.dynamicTypeSize) private var textSize
    @Environment(\.scenePhase) private var scenePhase
    @State private var touching = false
    @State private var frozen: Snapshot?
    @State private var warmed = [PageKey]()
    @State private var translation = MiniPageTranslation()
    private var shift: CGFloat {
        get { translation.shift }
        nonmutating set { translation.shift = newValue }
    }
    @State private var settling = false
    @State private var settleOffset: CGFloat?
    @State private var ignoreUntilLift = false
    @State private var generation = 0
    @State private var showSpeed = false
    @Environment(\.displayScale) private var displayScale

    private var motionEnabled: Bool { !reduceMotion && settings.bool(LookKey.animations) }

    private struct Page: Identifiable {
        let id: String
        let track: Track
        let slot: Int
        let occurrence: Int?
        var key: PageKey { .init(id: id, slot: slot, occurrence: occurrence) }
    }
    private struct PageKey: Hashable {
        let id: String
        let slot: Int
        let occurrence: Int?
    }
    private struct Snapshot {
        let position: Int
        let queue: Int
        let selection: Int
        let readout: MiniReadout
        let pages: [Page] // сначала текущая; порядок/дубли не меняются, пока едет лента
        let left: GestureAction
        let right: GestureAction
        let motion: Bool

        func neighbor(_ direction: SwipeDirection) -> Page? {
            pages.first { $0.slot == CoverCarousel.slot(direction) }
        }
    }

    var body: some View {
        if RemoteControl.shared.isActive {
            RemoteMiniPlayer(compact: compact, occluded: occluded, open: open)
                .background(MiniPlayerSurface(height: compact ? BottomChrome.circle : BottomChrome.miniHeight))
                .transition(.opacity)
        } else if let track = engine.current {
            GeometryReader { geo in
                let width = geo.size.width
                let height = geo.size.height
                let idle = Page(id: track.ref, track: track, slot: 0, occurrence: currentOccurrence)
                // Keep up to two inert neighboring cards mounted only after idle preparation.
                // Their IDs match the freshly validated snapshot, so the first pan does not insert views.
                let candidates = frozen == nil && !occluded && motionEnabled && width > 0
                    ? pageCandidates(track) : [idle]
                let prefetch = prefetchInputs(track: track, width: width, pages: candidates)
                let pages = presentedPages(idle: idle, candidates: candidates, keys: prefetch.keys)
                ZStack(alignment: .leading) {
                    ForEach(pages) { page in
                        MiniTrackCard(track: page.track, compact: compact, live: (frozen == nil || !motionEnabled) && page.slot == 0,
                                      captured: page.slot == 0 && motionEnabled ? frozen?.readout : nil,
                                      snapshotPlaying: motionEnabled ? frozen?.readout.playing : nil,
                                      occluded: occluded, open: open, showSpeed: $showSpeed)
                            .frame(width: width, height: height)
                            .allowsHitTesting(frozen == nil && page.slot == 0)
                            .accessibilityHidden(page.slot != 0)
                            .opacity(page.slot == 0 || frozen != nil ? 1 : 0)
                            .offset(x: CGFloat(page.slot) * CoverCarousel.step(width: width))
                            .transition(.identity)
                    }
                }
                .modifier(MiniDragOffset(translation: translation, settleOffset: settleOffset, motionEnabled: motionEnabled))
                .frame(width: width, height: height, alignment: .leading)
                .clipShape(RoundedRectangle(cornerRadius: MiniStyle.current(settings).corners.radius(height: height), style: .continuous))
                .contentShape(Rectangle())
                .gesture(
                    MiniHorizontalPan(
                        began: { dx, pan in beginPan(dx: dx, width: width, pan: pan) },
                        changed: { dx in movePan(dx: dx, width: width) },
                        ended: { dx, dy, velocity in endPan(dx: dx, dy: dy, velocity: velocity, width: width) },
                        cancelled: cancelPan
                    )
                )
                .onChange(of: motionEnabled) { _, enabled in
                    if !enabled { warmed.removeAll() }
                    interrupt()
                }
                .onChange(of: occluded) { _, hidden in
                    if hidden { warmed.removeAll(); interrupt() }
                }
                .task(id: prefetch) {
                    // Не ставим новую задачу декодирования на каждый промежуточный размер при сворачивании панели.
                    guard prefetch.keys.count > 1 else { return }
                    try? await Task.sleep(for: .milliseconds(150))
                    guard !Task.isCancelled else { return }
                    // Готовим максимум две обложки до касания, штатный загрузчик сам ограничивает очередь.
                    for px in prefetch.pixels where !prefetch.sources.isEmpty {
                        ImageLoader.shared.prefetch(prefetch.sources, px: px)
                    }
                    // A task cancelled by an active gesture cannot publish warmed neighbors late.
                    warmed = prefetch.keys
                }
                .task(id: settling ? generation : nil) { [token = generation, settling] in
                    guard settling else { return }
                    // SwiftUI может прервать анимацию при обновлении дерева.
                    try? await Task.sleep(for: .milliseconds(300))
                    guard !Task.isCancelled, generation == token else { return }
                    reset()
                }
                .onChange(of: scenePhase) { _, phase in
                    if phase != .active { touching = false; reset() }
                }
                .onChange(of: textSize) { _, _ in interrupt() }
                .onChange(of: width) { _, _ in interrupt() }
                .onChange(of: engine.pos) { _, _ in queueChanged() }
                .onChange(of: currentOccurrence) { _, _ in queueChanged() }
                .onChange(of: track.ref) { _, _ in queueChanged() }
                .onDisappear { touching = false; warmed.removeAll(); reset() }
            }
            .onAppear { Haptics.preparePlayer() }
            .sheet(isPresented: $showSpeed) {
                SpeedSheet()
                    .presentationDetents([.height(PlayerMetrics.Sheets.speedHeight), .large])
                    .presentationBackground(.ultraThinMaterial)
            }
        }
    }

    private func pageCandidates(_ track: Track) -> [Page] {
        pageCandidates(track, left: Gestures.action(settings, .mini, .left),
                       right: Gestures.action(settings, .mini, .right))
    }

    private func pageCandidates(_ track: Track, left: GestureAction, right: GestureAction) -> [Page] {
        var pages = [Page(id: track.ref, track: track, slot: 0, occurrence: currentOccurrence)]
        for (direction, action) in [(SwipeDirection.left, left), (.right, right)] {
            if let neighbor = engine.neighbor(for: action), let occurrence = neighborOccurrence(for: action) {
                let slot = CoverCarousel.slot(direction)
                let id = CoverCarousel.pageID(neighbor.ref, slot: slot, taken: pages.map(\.id))
                pages.append(Page(id: id, track: neighbor, slot: slot, occurrence: occurrence))
            }
        }
        return pages
    }

    private func presentedPages(idle: Page, candidates: [Page], keys: [PageKey]) -> [Page] {
        guard motionEnabled else { return [idle] }
        if let frozen { return frozen.pages }
        guard !occluded, keys == warmed else { return [idle] }
        return candidates
    }

    private func snapshot(_ track: Track) -> Snapshot {
        let left = Gestures.action(settings, .mini, .left)
        let right = Gestures.action(settings, .mini, .right)
        return Snapshot(position: engine.pos, queue: engine.roomQueueGeneration, selection: engine.timelineGeneration,
                        readout: MiniReadout(track, engine), pages: pageCandidates(track, left: left, right: right),
                        left: left, right: right, motion: motionEnabled)
    }

    /// Индекс в tracks — именно вхождение в очереди; ref у повторяющихся записей один.
    private var currentOccurrence: Int? {
        engine.order.indices.contains(engine.pos) ? engine.order[engine.pos] : nil
    }

    private func neighborOccurrence(for action: GestureAction) -> Int? {
        let mode = RoomRules.loop(engine.repeatMode, inRoom: engine.inRoom)
        guard let pos = CoverCarousel.neighborPos(action, pos: engine.pos, length: engine.order.count, repeat: mode),
              engine.order.indices.contains(pos) else { return nil }
        return engine.order[pos]
    }

    private struct PrefetchInputs: Hashable {
        let sources: [URL]
        let pixels: [Int]
        let keys: [PageKey]
    }

    private func prefetchInputs(track: Track, width: CGFloat, pages: [Page]) -> PrefetchInputs {
        guard pages.count > 1 else { return .init(sources: [], pixels: [], keys: []) }
        let keys = pages.map(\.key)
        let style = MiniStyle.current(settings)
        guard style.cover != .hidden || style.background == .cover else {
            return .init(sources: [], pixels: [], keys: keys)
        }
        var sources: [URL] = []
        for page in pages where page.slot != 0 && page.track.ref != track.ref {
            if let source = CoverImage.source(page.track.coverURL), !sources.contains(source) {
                sources.append(source)
            }
        }
        var pixels: [Int] = []
        if style.cover != .hidden {
            // CoverRing задаёт 40 pt, при кольце сама картинка изнутри — 31 pt.
            let side: CGFloat = style.progress.contains(.ring) ? 31 : 40
            pixels.append(CoverSize.neededPx(side, scale: displayScale))
        }
        if style.background == .cover, width > 0 {
            let px = CoverSize.neededPx(width, scale: displayScale)
            if !pixels.contains(px) { pixels.append(px) }
        }
        return .init(sources: sources, pixels: pixels, keys: keys)
    }

    private func beginPan(dx: CGFloat, width: CGFloat, pan: UIPanGestureRecognizer) {
        guard !occluded, width > 0, let current = engine.current else { return }
        transit?.cancel()
        // A fresh .began supersedes any missing lift from the previous recognizer.
        if settling || touching || ignoreUntilLift { reset() }
        touching = true
        let frame = snapshot(current) // revalidate actual permission/occurrence at the start of the gesture
        var transaction = Transaction(animation: nil)
        transaction.disablesAnimations = true
        withTransaction(transaction) {
            generation &+= 1
            frozen = frame
            if frame.motion {
                let offset = dragOffset(dx: dx, width: width, frame: frame)
                if shift != offset { shift = offset }
            }
        }
        let token = generation
        Task { @MainActor [weak pan] in
            while generation == token, touching, !settling {
                try? await Task.sleep(nanoseconds: 250_000_000)
                guard !Task.isCancelled, generation == token, touching, !settling else { return }
                if pan?.view?.window == nil || (pan?.state != .began && pan?.state != .changed) {
                    touching = false
                    reset()
                    return
                }
            }
        }
    }

    private func dragOffset(dx: CGFloat, width: CGFloat, frame: Snapshot) -> CGFloat {
        let free = frame.neighbor(dx < 0 ? .left : .right) != nil
        return MiniPageMotion.offset(dx: dx, width: width, free: free)
    }

    private func movePan(dx: CGFloat, width: CGFloat) {
        // Frozen pages already own the gesture. Do not query the live engine or preferences on each sample.
        guard touching, !ignoreUntilLift, !settling, width > 0, let frame = frozen, frame.motion else { return }
        let offset = dragOffset(dx: dx, width: width, frame: frame)
        guard shift != offset else { return }
        var transaction = Transaction(animation: nil)
        transaction.disablesAnimations = true
        withTransaction(transaction) { shift = offset }
    }

    private func endPan(dx: CGFloat, dy: CGFloat, velocity: CGFloat, width: CGFloat) {
        defer { touching = false; ignoreUntilLift = false }
        guard touching, !ignoreUntilLift, !settling, let frame = frozen else { return }
        guard matchesCurrent(frame),
              let direction = MiniPageMotion.release(dx: dx, dy: dy, velocity: velocity, width: width)
        else { finish(at: 0); return }
        let action = direction == .left ? frame.left : frame.right
        if let neighbor = frame.neighbor(direction),
           engine.neighbor(for: action)?.ref == neighbor.track.ref,
           neighborOccurrence(for: action) == neighbor.occurrence {
            settling = true
            Haptics.trackStep(at: engine.pos) { engine.swipe(to: action) } // звук переключается один раз, не после анимации
            // В комнате, при изменившихся правах или очереди команда может не быть принята локально.
            let arrived = engine.pos != frame.position && engine.current?.ref == neighbor.track.ref &&
                currentOccurrence == neighbor.occurrence
            finish(at: arrived ? -CGFloat(neighbor.slot) * CoverCarousel.step(width: width) : 0)
        } else {
            if action == .like { GestureRunner.perform(action, track: frame.pages[0].track) }
            finish(at: 0)
        }
    }

    private func cancelPan() {
        guard touching else { return }
        defer { touching = false; ignoreUntilLift = false }
        if !settling, frozen != nil { finish(at: 0) }
    }

    private func queueChanged() {
        // Во время отпускания страницы уже заморожены. Завершение всегда открывает реальный текущий трек.
        guard let frame = frozen, !settling, !matchesCurrent(frame) else { return }
        interrupt()
    }

    private func matchesCurrent(_ frame: Snapshot) -> Bool {
        engine.pos == frame.position && engine.roomQueueGeneration == frame.queue &&
            engine.timelineGeneration == frame.selection && currentOccurrence == frame.pages[0].occurrence &&
            engine.current?.ref == frame.pages[0].track.ref
    }

    private func interrupt() {
        let held = touching
        reset()
        ignoreUntilLift = held
    }

    private func finish(at target: CGFloat) {
        guard motionEnabled, shift != target else { reset(); return }
        settling = true
        let token = generation
        // A replaced animation may lose completion. Never reset a newer gesture.
        Task { @MainActor in
            try? await Task.sleep(nanoseconds: 450_000_000)
            guard !Task.isCancelled, generation == token, settling else { return }
            reset()
        }
        withAnimation(.easeOut(duration: 0.20), completionCriteria: .removed) {
            settleOffset = target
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
            settleOffset = nil
            settling = false
            ignoreUntilLift = false
        }
    }
}

/// Смещение наблюдает только модификатор ленты, а не тело мини-плеера с карточками и изображениями.
@MainActor @Observable private final class MiniPageTranslation {
    var shift: CGFloat = 0
}

private struct MiniDragOffset: ViewModifier {
    let translation: MiniPageTranslation
    let settleOffset: CGFloat?
    let motionEnabled: Bool

    func body(content: Content) -> some View {
        content.offset(x: motionEnabled ? (settleOffset ?? translation.shift) : 0)
    }
}

/// Стабильный распознаватель на неподвижной рамке капсулы; палец и координаты не зависят
/// от смещения страниц. Как у свайпа строки трека, вертикаль и левый край отданы родителю.
private struct MiniHorizontalPan: UIGestureRecognizerRepresentable {
    let began: @MainActor (CGFloat, UIPanGestureRecognizer) -> Void
    let changed: @MainActor (CGFloat) -> Void
    let ended: @MainActor (CGFloat, CGFloat, CGFloat) -> Void
    let cancelled: @MainActor () -> Void

    func makeCoordinator(converter: CoordinateSpaceConverter) -> Coordinator { Coordinator() }

    func makeUIGestureRecognizer(context: Context) -> UIPanGestureRecognizer {
        let recognizer = UIPanGestureRecognizer()
        recognizer.delegate = context.coordinator
        recognizer.maximumNumberOfTouches = 1
        recognizer.cancelsTouchesInView = true
        return recognizer
    }

    func handleUIGestureRecognizerAction(_ recognizer: UIPanGestureRecognizer, context: Context) {
        let translation = recognizer.translation(in: recognizer.view?.window)
        switch recognizer.state {
        case .began: began(translation.x, recognizer)
        case .changed: changed(translation.x)
        case .ended: ended(translation.x, translation.y, recognizer.velocity(in: recognizer.view?.window).x)
        case .cancelled, .failed: cancelled()
        default: break
        }
    }

    final class Coordinator: NSObject, UIGestureRecognizerDelegate {
        func gestureRecognizer(_ recognizer: UIGestureRecognizer, shouldReceive touch: UITouch) -> Bool {
            guard let window = recognizer.view?.window else { return false }
            return touch.location(in: window).x >= SwipeIntent.edgeWidth
        }

        func gestureRecognizerShouldBegin(_ recognizer: UIGestureRecognizer) -> Bool {
            guard let pan = recognizer as? UIPanGestureRecognizer else { return false }
            let delta = pan.translation(in: pan.view?.window)
            let vector = delta == .zero ? pan.velocity(in: pan.view?.window) : delta
            return MiniPageMotion.beginsHorizontally(dx: vector.x, dy: vector.y)
        }
    }
}

/// Значения исходной карточки на момент касания: прогресс и подпись не перескакивают
/// на начало новой песни, даже когда звук уже переключился, а старая капсула еще уезжает.
private struct MiniReadout {
    let fraction: Double
    let artist: String
    let sound: [String]?
    let loading: Bool
    let playing: Bool
    let instant: Date

    @MainActor init(_ track: Track, _ engine: PlaybackEngine) {
        instant = Date()
        fraction = engine.duration > 0 ? min(1, max(0, engine.position / engine.duration)) : 0
        let name = ReuploadStore.shared.artistLine(for: track)
        artist = engine.playsFrom(for: track).map { "\(name) · \($0)" } ?? name
        sound = engine.ownSoundParts
        loading = engine.isLoading
        playing = engine.transportPlaying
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
    let snapshotPlaying: Bool?
    let occluded: Bool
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


    private var playing: Bool { snapshotPlaying ?? engine.transportPlaying }

    var body: some View {
        // Значки 22 pt, область нажатия 44 pt. Сокращаем промежутки вместо сжатия названия.
        HStack(spacing: VisualBeta.enabled ? 0 : (compact ? Sp.s1 : 6)) {
            strip(track, current: live || captured != nil)
                .frame(maxWidth: .infinity, alignment: .leading)
            if !compact && !VisualBeta.enabled {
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
                SonarIcon(playing ? .pause : .play, filled: true, size: 22)
                    .foregroundStyle(Theme.text)
                    .contentTransition(.opacity)
                    .frame(width: 44, height: 44)
                    .contentShape(Rectangle())
            }
            .buttonStyle(PressableStyle(scale: 0.82))
            .accessibilityLabel(playing ? t("Пауза") : t("Играть"))
            if VisualBeta.enabled && !compact {
                Button { Haptics.trackStep(at: engine.pos) { engine.next() } } label: {
                    SonarIcon(.next, filled: true, size: 22)
                        .foregroundStyle(Theme.text)
                        .frame(width: 44, height: 44).contentShape(Rectangle())
                }
                .buttonStyle(PressableStyle(scale: 0.85, haptic: false))
                .accessibilityLabel(t("Следующий трек"))
            }
        }
        .padding(.leading, style.cover == .hidden ? Sp.s3 : (compact ? 6 : Sp.s2))
        .padding(.trailing, compact ? Sp.s1 : 6)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(alignment: .leading) {
            // «Заливка фона»: пройденная часть капсулы светлее
            if indicators.contains(.fill) {
                MiniProgressReadout(live: live, frozen: captured?.fraction) { progress in
                    GeometryReader { proxy in
                        Rectangle()
                            .fill(Theme.text.opacity(0.12))
                            .frame(width: proxy.size.width * progress)
                            .animation(.linear(duration: 0.25), value: progress)
                    }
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
                MiniProgressReadout(live: live, frozen: captured?.fraction) { progress in
                    GeometryReader { proxy in
                        ZStack(alignment: .leading) {
                            Capsule().fill(Theme.text.opacity(0.12))
                            Capsule()
                                .fill(Theme.accent)
                                .frame(width: max(Self.lineHeight, proxy.size.width * progress))
                                .animation(.linear(duration: 0.25), value: progress)
                        }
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
        guard live, let from = engine.playsFrom(for: track) else { return artist }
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
                MiniProgressReadout(live: live, frozen: captured?.fraction) { progress in
                    CoverRing(url: track.coverURL, progress: current ? progress : 0, side: 40,
                              ring: indicators.contains(.ring), round: style.cover == .circle,
                              loading: captured?.loading ?? (live && engine.isLoading))
                        .coverDestination(.mini, ref: live ? track.ref : nil, radius: style.cover == .circle ? 20 : 8,
                                          inset: indicators.contains(.ring) ? 4.5 : 0)
                }
            } else {
                Color.clear.frame(width: 6, height: 1)
            }
            VStack(alignment: .leading, spacing: 1) {
                HStack(spacing: 6) {
                    if current {
                        MarqueeText(text: ReuploadStore.shared.title(for: track), font: Self.titleFont, color: Theme.text, pausedAt: captured?.instant, suspended: occluded)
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
                    if current {
                        MarqueeText(text: artistLine(track), font: Self.artistFont, color: Theme.textSecondary, pausedAt: captured?.instant, suspended: occluded)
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

/// Тики позиции (4 Гц) инвалидируют только выбранный индикатор, без пересборки карточки и текста.
private struct MiniProgressReadout<Content: View>: View {
    let live: Bool
    let frozen: Double?
    @ViewBuilder let content: (Double) -> Content
    @Environment(PlaybackEngine.self) private var engine

    var body: some View {
        let fraction: Double = if let frozen { frozen }
            else if live, engine.duration > 0 { min(1, max(0, engine.position / engine.duration)) }
            else { 0 }
        content(fraction)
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
