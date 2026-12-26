import SwiftUI

/// Обложка: картинка по ссылке или нота на тёмном. Грузит `ImageLoader` (кэш в памяти и на диске, копия под размер
/// блока): из памяти — сразу, из сети — мягкое появление 120 мс (FIXES Э5б §5).
struct CoverImage: View {
    let url: String?
    var cornerRadius: CGFloat = 10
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
        let px = side > 0 ? CoverSize.neededPx(side, scale: displayScale) : 0
        // из памяти — в том же кадре, ещё до замера; при смене размера (анимация кольца, раскладка плеера) старая
        // картинка того же источника остаётся, пока не придёт крупнее
        let shown = (loadedSource == source ? image : nil)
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
            .task(id: "\(source?.absoluteString ?? "")|\(reload ? px : loadedPx)|\(cacheOnly)") {
                guard px > 0, reload || image == nil, let source else { return }
                if let hit = ImageLoader.shared.cached(source, px: px) {
                    image = hit
                    loadedSource = source
                    loadedPx = px
                    return
                }
                let loaded = await ImageLoader.shared.image(source, px: px)
                guard !Task.isCancelled else { return }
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
    var playing: Bool
    var color: Color

    var body: some View {
        TimelineView(.animation(minimumInterval: 1 / 30, paused: !playing)) { context in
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
/// medium, исполнитель `small`, длительность `meta` простым текстом, «⋯» 44×44. Играющий — название акцентом, вместо
/// длительности — столбики. «⋯» и долгое нажатие — лист трека, свайп вбок — действие из «Жестов» (`gestures.library.*`).
struct TrackRow: View {
    /// Сторона обложки строки (под неё же подгрузка заранее, `coverPrefetch`).
    static let coverSide: CGFloat = 44
    let track: Track
    var playing = false
    /// Убрать из списка, где показан (Любимые, плейлист) — пункт «Удалить из плейлиста» в листе.
    var remove: (@MainActor () -> Void)?
    /// Свайп вбок — жест из «Жестов». false — там, где вбок листаются страницы («Недавнее» на Главной).
    var swipes = true
    /// Строка под исполнителем — почему трек здесь (подборки Главной); пусто — нет строки.
    var note: String = ""
    /// Своё меню трека вместо общего `router.trackMenu` — для листов, поверх которых общий лист не покажется.
    var onMenu: (@MainActor () -> Void)?
    let action: @MainActor () -> Void
    @Environment(PlaybackEngine.self) private var engine
    @Environment(Router.self) private var router
    @Environment(\.libraryDensity) private var density

    var body: some View {
        HStack(spacing: Sp.s3) {
            Button(action: action) {
                HStack(spacing: Sp.s3) {
                    CoverImage(url: track.coverURL, cornerRadius: 6)
                        .frame(width: Self.coverSide, height: Self.coverSide)
                    VStack(alignment: .leading, spacing: 1) {
                        TrackTitle(track: track, playing: playing)
                        if !note.isEmpty {
                            Text(note)
                                .sonarFont(.meta)
                                .foregroundStyle(Theme.textTertiary)
                                .lineLimit(1)
                        }
                        // трек Spotify играет из другого сервиса: «играет с SoundCloud» (источник ещё не найден — строки нет)
                        if playing, let from = engine.playsFrom(for: track) {
                            Text(from)
                                .sonarFont(.meta)
                                .foregroundStyle(Theme.textTertiary)
                                .lineLimit(1)
                                .transition(.opacity)
                        }
                    }
                    Spacer(minLength: Sp.s1)
                }
                .frame(minHeight: 44)
                .contentShape(Rectangle())
            }
            .buttonStyle(PressableStyle(scale: 0.98, haptic: false))
            .simultaneousGesture(LongPressGesture(minimumDuration: 0.45).onEnded { _ in open() })

            if LibraryStore.shared.sound(for: track.ref) != nil {
                // свой звук трека («Для этого трека»): скорость, тон, реверб или эквалайзер только у него
                SonarIcon(.sliders, size: 14)
                    .foregroundStyle(Theme.accent.opacity(0.85))
                    .transition(.scale(scale: 0.6).combined(with: .opacity))
                    .accessibilityLabel(t("Свой звук трека"))
            }

            DurationPill(ms: track.durationMs, playing: playing, isPlaying: engine.isPlaying)

            Button(action: open) {
                SonarIcon(.more, size: 20)
                    .foregroundStyle(Theme.textSecondary)
                    .frame(width: 44, height: 44)
                    .contentShape(Rectangle())
            }
            .buttonStyle(PressableStyle(scale: 0.85))
            .accessibilityLabel(t("Меню трека"))
        }
        .frame(minHeight: density.minHeight)
        // свайпы из Профиль → Жесты → Медиатека (по умолчанию — «Играть следующим»)
        .modifier(OptionalTrackSwipe(on: swipes, track: track, remove: remove))
        .opacity(track.available ? 1 : 0.4)
        .animation(Motion.spring, value: LibraryStore.shared.sound(for: track.ref) != nil)
    }

    private func open() {
        if let onMenu { onMenu() } else { router.showMenu(track, remove: remove) }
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
    private var downloads: DownloadStore { DownloadStore.shared }
    private var removed: Bool { RemovedTracks.shared.refs.contains(track.ref) }

    var body: some View {
        VStack(alignment: .leading, spacing: 1) {
            HStack(spacing: Sp.s1 + 2) {
                if removed {
                    SonarIcon(.close, size: 14)
                        .foregroundStyle(Theme.danger)
                        .accessibilityLabel(t("Трек удалён с SoundCloud — возможно, по жалобе правообладателя. Это не ошибка Sonar"))
                }
                if downloads.isDownloaded(track.ref) {
                    SonarIcon(.download, size: 14)
                        .foregroundStyle(Theme.textTertiary)
                        .transition(.scale.combined(with: .opacity))
                }
                Text(track.title)
                    .sonarFont(.body, weight: .medium)
                    .foregroundStyle(playing ? Theme.accent : Theme.text)
                    .lineLimit(1)
            }
            HStack(spacing: 5) {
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
                    .lineLimit(1)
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
                    .sonarFont(.meta, mono: true)
                    .foregroundStyle(Theme.textTertiary)
                    .transition(.opacity)
            }
        }
        .frame(minWidth: 32, alignment: .trailing)
        .animation(Motion.spring, value: playing)
    }
}

/// Свайпы строки — только если они не мешают листать (`TrackRow.swipes`).
private struct OptionalTrackSwipe: ViewModifier {
    let on: Bool
    let track: Track
    let remove: (@MainActor () -> Void)?

    func body(content: Content) -> some View {
        if on {
            content.trackSwipe(.library, track: track, remove: remove)
        } else {
            content
        }
    }
}
