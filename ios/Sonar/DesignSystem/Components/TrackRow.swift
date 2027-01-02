import SwiftUI

/// Обложка: картинка по ссылке или нота на тёмном. Грузит `ImageLoader` (кэш в памяти и на диске, копия под размер
/// блока): из памяти — сразу, из сети — мягкое появление 120 мс (FIXES Э5б §5).
struct CoverImage: View {
    let url: String?
    var cornerRadius: CGFloat = 10
    var blurredBackdrop = false
    @State private var offscreen = false
    @Environment(\.displayScale) private var displayScale
    @State private var side: CGFloat = 0
    @State private var image: UIImage?
    /// Чья картинка в `image` и под какой размер её грузили.
    @State private var loadedSource: URL?
    @State private var loadedPx = 0

    /// Скачанный трек или кэш волны — обложка с телефона (в офлайне сеть закрыта, `docs/OFFLINE.md` §7).
    @MainActor static func source(_ url: String?) -> URL? {
        guard let url else { return nil }
        return DownloadStore.shared.localCover(url) ?? WaveCache.shared.localCover(url) ?? URL(string: url)
    }

    /// Размер обложки строки в пикселях — им же подгрузка заранее и первый кадр до замера.
    static let rowPx = CoverSize.neededPx(TrackRow.coverSide, scale: CoverSize.maxScale)

    /// Обложки строк `tracks`, которые покажутся следом, — заранее, под размер обложки строки.
    @MainActor static func prefetch(_ tracks: some Collection<Track>) {
        ImageLoader.shared.prefetch(tracks.compactMap { source($0.coverURL) }, px: rowPx)
    }

    var body: some View {
        let source = Self.source(url)
        let requested = side > 0 ? CoverSize.neededPx(side, scale: displayScale) : 0
        let px = blurredBackdrop ? min(CoverDecoder.backdropPixels, requested) : requested
        // из памяти — в том же кадре, ещё до замера; при смене размера (анимация кольца, раскладка плеера) старая
        // картинка того же источника остаётся, пока не придёт крупнее
        let shown = offscreen ? nil : (loadedSource == source ? image : nil)
            ?? source.flatMap { ImageLoader.shared.cached($0, px: px > 0 ? px : Self.rowPx) }
        let reload = source != loadedSource || px > loadedPx + loadedPx / 5
        let cacheOnly = source?.isFileURL == false && OfflineMode.shared.isOn
        // размер задаёт подложка, а не картинка: не квадратная обложка не раздувает блок (иначе замер ↔ ключ по кругу)
        (shown == nil ? Theme.raised : Color.clear)
            .overlay {
                if let shown {
                    Image(uiImage: shown).resizable().scaledToFill().transition(.opacity)
                } else {
                    SonarIcon(.music, size: 20).foregroundStyle(Theme.textTertiary)
                }
            }
            .clipShape(RoundedRectangle(cornerRadius: cornerRadius, style: .continuous))
            .onGeometryChange(for: CGFloat.self) { max($0.size.width, $0.size.height) } action: { side = $0 }
            .onAppear { offscreen = false }
            .onDisappear {
                offscreen = true
                image = nil
                loadedSource = nil
                loadedPx = 0
            }
            .task(id: offscreen ? nil : "\(source?.absoluteString ?? "")|\(reload ? px : loadedPx)|\(cacheOnly)") {
                guard !offscreen, !Task.isCancelled else { return }
                guard let source else {
                    image = nil
                    loadedSource = nil
                    loadedPx = 0
                    return
                }
                guard px > 0, reload || image == nil else { return }
                if let hit = ImageLoader.shared.cached(source, px: px) {
                    image = hit
                    loadedSource = source
                    loadedPx = px
                    return
                }
                let loaded = await ImageLoader.shared.image(source, px: px)
                guard !Task.isCancelled, !offscreen else { return }
                withAnimation(.easeOut(duration: 0.12)) {
                    if let loaded { image = loaded } else if loadedSource != source { image = nil }
                    loadedSource = source
                    loadedPx = px
                }
            }
    }
}

extension View {
    /// Строка `index` появилась — обложки следующих `CoverImage.ahead` строк списка заранее (FIXES Э5б §5.1).
    func coverPrefetch(_ tracks: [Track], from index: Int) -> some View {
        onAppear {
            let next = tracks.dropFirst(index + 1).prefix(CoverImage.ahead)
            CoverImage.prefetch(next)
        }
    }
}

extension CoverImage {
    /// Сколько строк вперёд подгружать.
    static let ahead = 15
}

/// Столбики «сейчас играет» (в плашке длительности, `IMG_6770`): играет — прыгают, пауза — замирают.
struct EqualizerBars: View {
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    var playing: Bool
    var color: Color

    var body: some View {
        TimelineView(.animation(minimumInterval: 1 / 30, paused: scenePhase != .active || !playing || reduceMotion)) { context in
            let t = context.date.timeIntervalSinceReferenceDate
            HStack(alignment: .center, spacing: 2.5) {
                ForEach(0 ..< 4, id: \.self) { i in
                    let phase = Double(i) * 1.7
                    let level = playing ? 0.35 + 0.65 * abs(sin(t * (3.1 + Double(i) * 0.6) + phase)) : [0.6, 1, 0.75, 0.5][i]
                    Capsule()
                        .fill(color)
                        .frame(width: 3, height: 4 + 10 * level)
                }
            }
            .frame(height: 14)
        }
    }
}

/// Строка трека, компактный вид (IOS_COMPACT Э3, макет `design/ios-compact/`): обычная высота 56, обложка 44, название `body`
/// medium, исполнитель `small`, длительность цифрами одной ширины, «⋯» 44×44. Играющий — название акцентом, вместо
/// длительности — столбики. «⋯» и долгое нажатие — лист трека, свайп вбок — действие из «Жестов» (`gestures.library.*`).
struct TrackRow: View {
    /// Сторона обложки строки (под неё же подгрузка заранее, `coverPrefetch`).
    static let coverSide = TrackLine.cover
    let track: Track
    var playing = false
    /// Убрать из списка, где показан (Любимые, плейлист) — пункт «Удалить из плейлиста» в листе.
    var remove: (@MainActor () -> Void)?
    /// Свайп вбок — жест из «Жестов». false — там, где вбок листаются страницы («Недавнее» на Главной).
    var swipes = true
    /// Строка под исполнителем — почему трек здесь (подборки Главной); пусто — нет строки.
    var note: String = ""
    var locked = false
    var occurrence: PlaylistOccurrence?
    /// Своё меню трека вместо общего `router.trackMenu` — для листов, поверх которых общий лист не покажется.
    var onMenu: (@MainActor () -> Void)?
    let action: @MainActor () -> Void
    @Environment(PlaybackEngine.self) private var engine
    @Environment(Router.self) private var router
    @Environment(\.libraryDensity) private var density
    @Environment(\.coverTransit) private var transit
    @Environment(\.displayScale) private var scale
    @State private var coverPosition = CoverPosition()
    @Environment(\.dynamicTypeSize) private var textSize

    private var stacked: Bool { textSize.isAccessibilitySize }
    private var customSound: Bool { LibraryStore.shared.sound(for: track.ref) != nil }

    var body: some View {
        HStack(alignment: stacked ? .top : .center, spacing: TrackLine.gap(dense: stacked || customSound)) {
            Button(action: playFromRow) {
                let layout = stacked
                    ? AnyLayout(VStackLayout(alignment: .leading, spacing: Sp.s1))
                    : AnyLayout(HStackLayout(spacing: TrackLine.gap(dense: false)))
                layout {
                    HStack(spacing: Sp.s2) {
                        CoverImage(url: track.coverURL, cornerRadius: TrackLine.coverRadius)
                            .frame(width: Self.coverSide, height: Self.coverSide)
                            .opacity(locked ? 0.3 : 1)
                            .onGeometryChange(for: CGRect.self) { $0.frame(in: .global) } action: { coverPosition.move(to: $0) }
                        if stacked { metadata }
                    }
                    labels.frame(maxWidth: .infinity, alignment: .leading)
                }
                .frame(minHeight: TrackLine.touch)
                .contentShape(Rectangle())
            }
            .buttonStyle(PressableStyle(scale: 0.98, haptic: false))
            .simultaneousGesture(LongPressGesture(minimumDuration: 0.45).onEnded { _ in open() })

            if !stacked { metadata }

            Button(action: { if locked { remove?() } else { open() } }) {
                SonarIcon(locked ? .trash : .more, size: TrackLine.actionIcon)
                    .foregroundStyle(Theme.textSecondary)
                    .frame(width: TrackLine.touch, height: TrackLine.touch)
                    .contentShape(Rectangle())
            }
            .buttonStyle(PressableStyle(scale: 0.85))
            .accessibilityLabel(locked ? t("Убрать из плейлиста") : t("Меню трека"))
        }
        .padding(.vertical, stacked ? Sp.s2 : 0)
        .frame(minHeight: density.minHeight)
        .overlay(alignment: .bottom) {
            if VisualBeta.enabled {
                Rectangle().fill(Theme.text.opacity(0.12))
                    .frame(height: 1 / max(scale, 1))
                    .padding(.leading, stacked ? 0 : Self.coverSide + TrackLine.gap(dense: false))
                    .allowsHitTesting(false).accessibilityHidden(true)
            }
        }
        // свайпы из Профиль → Жесты → Медиатека (по умолчанию — «Играть следующим»)
        .modifier(OptionalTrackSwipe(on: swipes, track: track, remove: remove, occurrence: occurrence))
        .opacity(track.available ? 1 : 0.4)
        .animation(Motion.spring, value: customSound)
    }

    private func playFromRow() {
        let previous = engine.timelineGeneration
        let frame = coverPosition.rect
        action()
        guard let transit, !locked, track.available, !router.playerOpen, engine.current?.ref == track.ref,
              previous != engine.timelineGeneration else { return }
        transit.start(track, generation: engine.timelineGeneration, from: .init(rect: frame, radius: TrackLine.coverRadius),
                      to: .mini, scale: scale)
        coverPosition.watch(transit)
    }

    private var labels: some View {
        let lines = TrackLine.lines(for: textSize)
        return VStack(alignment: .leading, spacing: 1) {
            TrackTitle(track: track, playing: playing, lines: lines)
                .opacity(locked ? 0.7 : 1)
            if locked {
                HStack(spacing: Sp.s1) {
                    SonarIcon(.lock, size: TrackLine.statusIcon)
                    Text(t("За лимитом этого плейлиста")).sonarFont(.meta)
                }.foregroundStyle(Theme.textSecondary)
            }
            if !note.isEmpty { detail(note, lines: lines) }
            if playing, let from = engine.playsFrom(for: track) {
                detail(from, lines: lines).transition(.opacity)
            }
        }
        .fixedSize(horizontal: false, vertical: true)
    }

    private func detail(_ text: String, lines: Int?) -> some View {
        Text(text).sonarFont(.meta).foregroundStyle(Theme.textTertiary).lineLimit(lines)
    }

    @ViewBuilder private var metadata: some View {
        if customSound {
            SonarIcon(.sliders, size: TrackLine.statusIcon)
                .foregroundStyle(Theme.accent.opacity(0.85))
                .transition(.scale(scale: 0.6).combined(with: .opacity))
                .accessibilityLabel(t("Свой звук трека"))
        }
        DurationPill(ms: track.durationMs, playing: playing, isPlaying: playing && engine.isPlaying)
    }

    private func open() {
        if locked { router.say(t("За лимитом этого плейлиста")); return }
        if let reason = occurrence?.blockedReason { router.say(reason); return }
        if let onMenu { onMenu() }
        else { router.trackMenu = TrackMenuItem(track: track, remove: remove, occurrence: occurrence) }
    }

    static func time(_ ms: Int) -> String {
        let seconds = max(0, ms / 1000)
        return String(format: "%d:%02d", seconds / 60, seconds % 60)
    }
}

/// Название (цветом темы, если играет; значок «скачан») и исполнитель.
struct TrackTitle: View {
    let track: Track
    var playing = false
    var lines: Int? = 1
    private var downloads: DownloadStore { DownloadStore.shared }
    private var removed: Bool { RemovedTracks.shared.refs.contains(track.ref) }

    var body: some View {
        VStack(alignment: .leading, spacing: 1) {
            HStack(alignment: .firstTextBaseline, spacing: Sp.s1 + 2) {
                if removed {
                    SonarIcon(.close, size: TrackLine.statusIcon)
                        .foregroundStyle(Theme.danger)
                        .accessibilityLabel(t("Трек удалён с SoundCloud — возможно, по жалобе правообладателя. Это не ошибка Sonar"))
                }
                if downloads.isDownloaded(track.ref) {
                    SonarIcon(.download, size: TrackLine.statusIcon)
                        .foregroundStyle(Theme.textTertiary)
                        .transition(.scale.combined(with: .opacity))
                }
                Text(track.title)
                    .sonarFont(.body, weight: .medium)
                    .foregroundStyle(playing ? Theme.accent : Theme.text)
                    .lineLimit(lines)
            }
            HStack(alignment: .firstTextBaseline, spacing: 5) {
                if track.explicit {
                    Text(verbatim: "E")
                        .font(Font.system(size: 9, weight: .bold))
                        .foregroundStyle(Theme.background)
                        .frame(width: 13, height: 13)
                        .background(Theme.textSecondary, in: RoundedRectangle(cornerRadius: 3))
                        .accessibilityLabel(t("Нецензурная лексика"))
                }
                Text(track.artist)
                    .sonarFont(.small)
                    .foregroundStyle(Theme.textSecondary)
                    .lineLimit(lines)
            }
        }
        .animation(Motion.spring, value: downloads.isDownloaded(track.ref))
    }
}

/// Длительность простым текстом (компактный вид — без рамки); у играющего — столбики.
struct DurationPill: View {
    let ms: Int
    var playing = false
    var isPlaying = false

    var body: some View {
        ZStack {
            if playing {
                EqualizerBars(playing: isPlaying, color: Theme.accent)
                    .transition(.scale(scale: 0.6).combined(with: .opacity))
            } else {
                Text(TrackRow.time(ms))
                    .font(TrackLine.time)
                    .fixedSize(horizontal: true, vertical: false)
                    .foregroundStyle(Theme.textTertiary)
                    .transition(.opacity)
            }
        }
        .frame(minWidth: 32, alignment: .trailing)
        .animation(Motion.spring, value: playing)
    }
}

extension PlaylistOccurrence {
    @MainActor var blockedReason: String? {
        let store = PlaylistStore.shared
        guard resolve(in: store, limit: nil, available: { _ in true }) != nil else {
            return t("Плейлист изменился. Открой его заново.")
        }
        if resolve(in: store, limit: SonarDeep.myPlaylistLimit, available: { _ in true }) == nil {
            return t("За лимитом этого плейлиста")
        }
        return OfflineMode.shared.filter.isAvailable(ref) ? nil : t("Офлайн")
    }
}

/// Свайпы строки — только если они не мешают листать (`TrackRow.swipes`).
private struct OptionalTrackSwipe: ViewModifier {
    let on: Bool
    let track: Track
    let remove: (@MainActor () -> Void)?
    let occurrence: PlaylistOccurrence?
    @Environment(Router.self) private var router

    func body(content: Content) -> some View {
        if on {
            content.trackSwipe(.library, track: track, remove: remove) { action in
                if action != .delete, let reason = occurrence?.blockedReason {
                    router.say(reason)
                    return
                }
                GestureRunner.perform(action, track: track, remove: remove, occurrence: occurrence)
            }
        } else {
            content
        }
    }
}
