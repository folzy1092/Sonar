import SwiftUI

/// Ползунок прогресса полного плеера в стиле `player.slider` (Профиль → Вид плеера): обычный, тонкий,
/// плавный (с ручкой), волнистый (пройденное — волной, пока играет), волновой (столбики). Перемотка —
/// пальцем по всей высоте; пока тянешь, ползунок толще.
struct PlayerSlider: View {
    let style: SliderStyle
    /// 0…1 — сколько пройдено.
    let fraction: Double
    let playing: Bool
    /// Для «Волнового»: столбики свои у каждого трека.
    var seed = ""
    var scrubbing = false
    var extraThickness: CGFloat = 0
    var showsWaveform = false
    var touch: TimelineTouchSurface.Actions?

    var body: some View {
        GeometryReader { proxy in
            let width = proxy.size.width
            ZStack(alignment: .leading) {
                if showsWaveform {
                    LocalWaveform(width: width, fraction: fraction,
                                  height: style == .wave_bars ? (scrubbing ? 34 : 28) : (scrubbing ? 22 : 16)) {
                        line(width: width, done: width * min(1, max(0, fraction)), height: (scrubbing ? 8 : 4) + extraThickness)
                    }
                } else {
                    track(width: width)
                }
            }
            .frame(maxHeight: .infinity)
            .contentShape(Rectangle())
            .overlay {
                if let touch { TimelineTouchSurface(actions: touch).accessibilityHidden(true) }
            }
        }
        .frame(height: style == .wave_bars ? PlayerMetrics.LyricsField.waveSliderHeight : 24)
        .accessibilityElement()
        .accessibilityLabel("Перемотка")
        .accessibilityValue("\(Int(fraction * 100)) %")
    }

    @ViewBuilder
    private func track(width: CGFloat) -> some View {
        let done = width * min(1, max(0, fraction))
        switch style {
        case .normal:
            line(width: width, done: done, height: (scrubbing ? 8 : 4) + extraThickness)
        case .thin:
            ZStack(alignment: .leading) {
                line(width: width, done: done, height: (scrubbing ? 4 : 2) + extraThickness)
                knob(size: scrubbing ? 14 : 0, at: done)
            }
        case .smooth:
            ZStack(alignment: .leading) {
                line(width: width, done: done, height: (scrubbing ? 8 : 6) + extraThickness)
                    .animation(scrubbing ? nil : .linear(duration: 0.25), value: fraction)
                knob(size: scrubbing ? 20 : 14, at: done)
                    .animation(scrubbing ? nil : .linear(duration: 0.25), value: fraction)
            }
        case .wavy:
            WavyLine(done: done, width: width, playing: playing, thick: scrubbing, extraThickness: extraThickness)
        case .wave_bars:
            bars(width: width)
        }
    }

    private func line(width: CGFloat, done: CGFloat, height: CGFloat) -> some View {
        ZStack(alignment: .leading) {
            Capsule().fill(Color.white.opacity(0.22))
            Capsule().fill(Color.white).frame(width: done)
        }
        .frame(width: width, height: height)
    }

    private func knob(size: CGFloat, at x: CGFloat) -> some View {
        Circle()
            .fill(Color.white)
            .frame(width: size, height: size)
            .shadow(color: .black.opacity(0.3), radius: 3, y: 1)
            .offset(x: x - size / 2)
    }

    private func bars(width: CGFloat) -> some View {
        let count = 48
        let heights = SliderStyle.bars(count: count, seed: seed)
        return HStack(alignment: .center, spacing: 2) {
            ForEach(0 ..< count, id: \.self) { i in
                let past = (Double(i) + 0.5) / Double(count) <= fraction
                Capsule()
                    .fill(past ? Color.white : Color.white.opacity(0.22))
                    .frame(height: max(4, (scrubbing ? 34 : 28) * heights[i]))
                    .animation(scrubbing ? nil : Motion.quick, value: past)
            }
        }
        .frame(width: width)
    }
}

/// «Волнистый»: пройденная часть — синусоида, которая бежит, пока играет; остальное — прямая.
private struct WavyLine: View {
    let done: CGFloat
    let width: CGFloat
    let playing: Bool
    var thick = false
    var extraThickness: CGFloat = 0
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        TimelineView(.animation(minimumInterval: 1 / 30, paused: scenePhase != .active || !playing || reduceMotion)) { context in
            let phase = playing && !reduceMotion ? context.date.timeIntervalSinceReferenceDate * 4 : 0
            Canvas { canvas, size in
                let mid = size.height / 2
                let lineWidth: CGFloat = (thick ? 4 : 3) + extraThickness
                var rest = Path()
                rest.move(to: CGPoint(x: done, y: mid))
                rest.addLine(to: CGPoint(x: size.width, y: mid))
                canvas.stroke(rest, with: .color(.white.opacity(0.22)), style: StrokeStyle(lineWidth: lineWidth, lineCap: .round))
                guard done > 1 else { return }
                var wave = Path()
                let amplitude: CGFloat = thick ? 4 : 3
                let step: CGFloat = 2
                var x: CGFloat = 0
                wave.move(to: CGPoint(x: 0, y: mid + amplitude * CGFloat(sin(-phase))))
                while x < done {
                    x = min(done, x + step)
                    wave.addLine(to: CGPoint(x: x, y: mid + amplitude * CGFloat(sin(Double(x) / 7 - phase))))
                }
                canvas.stroke(wave, with: .color(.white), style: StrokeStyle(lineWidth: lineWidth, lineCap: .round, lineJoin: .round))
            }
        }
        .frame(width: width)
    }
}

/// Весь ввод остаётся на TimelineTouchSurface. Изменение ширины выбирает другой
/// уровень карты в памяти и не перезапускает декодирование.
private struct LocalWaveform<Placeholder: View>: View {
    let width: CGFloat
    let fraction: Double
    let height: CGFloat
    @ViewBuilder let placeholder: () -> Placeholder
    @Environment(PlaybackEngine.self) private var engine
    @Environment(\.scenePhase) private var scenePhase
    @State private var ready: (request: Request, waveform: TimelineWaveform)?

    private struct Request: Equatable {
        let ref: String
        let generation: Int
        let owner: String
        let session: AccountStore.SessionStamp
        let url: URL
        let authorization: DownloadStore.SingleOutputAuthorization?

        /// Хранилища могут иметь разные файлы одной записи. Допускаем только совпавший файл.
        @MainActor func localFile() -> TimelineWaveformFile? {
            guard let file = TimelineWaveformFile(owner: owner, ref: ref, url: url) else { return nil }
            if let authorization, !authorization.isCurrent() { return nil }
            if DownloadStore.shared.singleOutputAuthorization(ref: ref)?.url == url ||
                WaveCache.shared.renderFile(ref)?.url == url ||
                RecentCache.shared.renderFile(ref)?.url == url ||
                TrackCache.shared.localURL(ref) == url ||
                BlendStitchCache.shared.localURL(ref) == url { return file }
            return nil
        }
    }

    private var source: Request? {
        guard scenePhase == .active, let ref = engine.current?.ref, let media = engine.timelineWaveformSource() else { return nil }
        let account = AccountStore.shared
        return Request(ref: ref, generation: engine.timelineGeneration,
                       owner: PlaybackSnapshotStore.accountKey(account.user?.id), session: account.sessionStamp,
                       url: media.url, authorization: media.authorization)
    }

    var body: some View {
        let request = source
        ZStack {
            if let ready, ready.request == request {
                drawing(ready.waveform)
            } else {
                placeholder()
            }
        }
        .task(id: request, priority: .utility) {
            guard !Task.isCancelled else { return }
            ready = nil
            guard let request, let file = request.localFile(),
                  let waveform = await TimelineWaveformCache.shared.waveform(for: file),
                  !Task.isCancelled, source == request, request.localFile() == file else { return }
            ready = (request, waveform)
        }
    }

    private func drawing(_ waveform: TimelineWaveform) -> some View {
        let peaks = waveform.peaks(width: Double(width))
        let progress = min(1, max(0, fraction))
        return Canvas { context, size in
            guard !peaks.isEmpty else { return }
            let step = size.width / CGFloat(peaks.count)
            let bar = max(0.5, step * 0.68)
            var path = Path()
            for i in peaks.indices {
                let h = max(1, size.height * CGFloat(peaks[i] / waveform.peak))
                let x = (CGFloat(i) + 0.5) * step - bar / 2
                path.addRoundedRect(in: CGRect(x: x, y: (size.height - h) / 2, width: bar, height: h),
                                    cornerSize: CGSize(width: bar / 2, height: bar / 2))
            }
            context.fill(path, with: .color(.white.opacity(0.22)))
            context.clip(to: Path(CGRect(x: 0, y: 0, width: size.width * progress, height: size.height)))
            context.fill(path, with: .color(.white))
        }
        .frame(width: width, height: height)
    }
}
