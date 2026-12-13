import SwiftUI

/// Визуальный язык «Эхо» (`docs/IOS_LOOK_R6.md`): каждое действие рождает одно тонкое кольцо из точки, где оно
/// случилось, а то, что звучит, окружено медленно расходящимися кольцами. Здесь — токены, чистая математика
/// (без состояния, годится для Canvas-замыканий и тестов) и три компонента: `EchoPulse`, `EchoRings`, `DepthBackdrop`.
/// Android переносит тот же язык позже (ANDROID_PARITY): числа держать в одном месте.
enum Echo {
    // MARK: Токены

    /// Толщина кольца: выбор вкладки, эхо, расходящиеся кольца.
    nonisolated static let ringWidth: CGFloat = 1
    /// Толщина кольца-прогресса мини-плеера.
    nonisolated static let progressWidth: CGFloat = 2

    /// Эхо: от 1× до 2,2× размера значка за 450 мс, прозрачность 0,9 → 0.
    nonisolated static let echoDuration: Double = 0.45
    nonisolated static let echoScaleMax: Double = 2.2
    nonisolated static let echoOpacityStart: Double = 0.9

    /// Расходящиеся кольца плеера: 3 штуки, период 2,4 с, радиус от 1,0 до 1,2 размера обложки.
    nonisolated static let ringCount = 3
    nonisolated static let ringPeriod: Double = 2.4
    nonisolated static let ringScaleMin: Double = 1.0
    nonisolated static let ringScaleMax: Double = 1.2
    nonisolated static let ringOpacityMax: Double = 0.35

    /// Изобаты: 3 линии 1 pt; прозрачность тёмной / светлой темы.
    nonisolated static let isobathCount = 3
    nonisolated static let isobathWidth: CGFloat = 1
    nonisolated static let isobathOpacityDark: Double = 0.06
    nonisolated static let isobathOpacityLight: Double = 0.08
    /// Положение линий по высоте (доля), шаг между ними; отклонение формы — не больше 6 % высоты.
    nonisolated static let isobathTop: Double = 0.30
    nonisolated static let isobathStep: Double = 0.15
    nonisolated static let isobathAmplitude: Double = 0.06
    /// Сколько отрезков в линии (точек на одну больше).
    nonisolated static let isobathSegments = 40

    /// Глубина: сверху `Theme.tint` с прозрачностью 0,1, к 60 % высоты прозрачно.
    nonisolated static let depthTint: Double = 0.1
    nonisolated static let depthFade: Double = 0.6

    // MARK: Эхо

    /// Размер кольца-эхо относительно значка, `progress` 0…1.
    nonisolated static func echoScale(_ progress: Double) -> Double {
        1 + (echoScaleMax - 1) * clamp01(progress)
    }

    /// Прозрачность кольца-эхо: 0,9 → 0.
    nonisolated static func echoOpacity(_ progress: Double) -> Double {
        echoOpacityStart * (1 - clamp01(progress))
    }

    // MARK: Расходящиеся кольца

    /// Фаза i-го кольца, [0, 1): кольца сдвинуты на 1/`ringCount` периода. Время — секунды (любое, хоть отрицательное).
    nonisolated static func ringPhase(time: Double, index: Int) -> Double {
        let x = time / ringPeriod + Double(index) / Double(ringCount)
        let t = x - x.rounded(.down)
        return t >= 1 ? 0 : t
    }

    /// Радиус кольца относительно размера обложки: 1,0 → 1,2.
    nonisolated static func ringScale(_ t: Double) -> Double {
        ringScaleMin + (ringScaleMax - ringScaleMin) * clamp01(t)
    }

    /// Прозрачность кольца: `0,35 × (1 − t)`.
    nonisolated static func ringOpacity(_ t: Double) -> Double {
        ringOpacityMax * (1 - clamp01(t))
    }

    // MARK: Изобаты

    /// Точки i-й изобаты (0 ..< `isobathCount`) в рамке `width × height`, слева направо. Форма — сумма трёх синусоид
    /// с фазами и амплитудами из детерминированного ГПСЧ по зерну: одно зерно — одна и та же линия. Линии идут на
    /// 30 / 45 / 60 % высоты, отклонение ≤ 6 % высоты, шаг между линиями 15 %, поэтому не пересекаются.
    nonisolated static func isobath(seed: UInt64, index: Int, width: Double, height: Double) -> [CGPoint] {
        var rng = SplitMix64(state: seed &+ UInt64(truncatingIfNeeded: index) &* 0x9E37_79B9_7F4A_7C15)
        let weights = [0.5, 0.3, 0.2]
        var waves: [(amp: Double, freq: Double, phase: Double)] = []
        for (k, weight) in weights.enumerated() {
            let amp = height * isobathAmplitude * weight * (0.6 + 0.4 * rng.nextUnit())
            let freq = 0.6 + Double(k) * 0.5 + 0.4 * rng.nextUnit()
            let phase = 2 * Double.pi * rng.nextUnit()
            waves.append((amp, freq, phase))
        }
        let base = height * (isobathTop + isobathStep * Double(index))
        var points: [CGPoint] = []
        points.reserveCapacity(isobathSegments + 1)
        for s in 0...isobathSegments {
            let u = Double(s) / Double(isobathSegments)
            var y = base
            for w in waves { y += w.amp * sin(2 * Double.pi * w.freq * u + w.phase) }
            points.append(CGPoint(x: width * u, y: min(max(y, 0), height)))
        }
        return points
    }

    /// Зерно формы изобат из ссылки трека: FNV-1a 64 по UTF-8 (`hashValue` между запусками разный). Нет трека — 0.
    nonisolated static func seed(for ref: String?) -> UInt64 {
        guard let ref, !ref.isEmpty else { return 0 }
        var h: UInt64 = 14_695_981_039_346_656_037
        for byte in ref.utf8 {
            h ^= UInt64(byte)
            h = h &* 1_099_511_628_211
        }
        return h
    }

    private nonisolated static func clamp01(_ x: Double) -> Double { min(max(x, 0), 1) }
}

/// SplitMix64: маленький детерминированный ГПСЧ (одно зерно — одна последовательность на всех платформах).
struct SplitMix64: Sendable {
    var state: UInt64

    nonisolated init(state: UInt64) { self.state = state }

    nonisolated mutating func next() -> UInt64 {
        state = state &+ 0x9E37_79B9_7F4A_7C15
        var z = state
        z = (z ^ (z >> 30)) &* 0xBF58_476D_1CE4_E5B9
        z = (z ^ (z >> 27)) &* 0x94D0_49BB_1331_11EB
        return z ^ (z >> 31)
    }

    /// Число в [0, 1).
    nonisolated mutating func nextUnit() -> Double {
        Double(next() >> 11) / 9_007_199_254_740_992
    }
}

/// Часы расходящихся колец: на паузе время замирает, после паузы идёт с того же места (кольца не прыгают).
struct EchoClock: Equatable, Sendable {
    private(set) var skipped: Double = 0
    private(set) var frozenAt: Double?

    nonisolated init(playing: Bool, now: Double) {
        frozenAt = playing ? nil : now
    }

    /// Время кольца, секунды; `now` — любые часы, лишь бы одни и те же.
    nonisolated func time(now: Double) -> Double { (frozenAt ?? now) - skipped }

    nonisolated mutating func set(playing: Bool, now: Double) {
        if playing {
            if let f = frozenAt {
                skipped += now - f
                frozenAt = nil
            }
        } else if frozenAt == nil {
            frozenAt = now
        }
    }
}

// MARK: - Кольцо-эхо

/// Одно кольцо из точки действия: при смене `trigger` от 1× до 2,2× рамки значка за 450 мс (easeOut), прозрачность
/// 0,9 → 0, цвет акцента. Оверлей той же рамки: раскладку не меняет, нажатия не ловит. «Меньше движения» — не рисуется.
struct EchoPulse<Trigger: Equatable>: ViewModifier {
    let trigger: Trigger
    let enabled: Bool
    let clip: CGFloat?
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    /// 1 — покоя (кольца нет, прозрачность 0); по смене `trigger`: скачок в 0 без анимации и ход до 1.
    @State private var progress: Double = 1

    func body(content: Content) -> some View {
        content
            .overlay {
                if enabled && !reduceMotion {
                    ring
                }
            }
            .onChange(of: trigger) { _, _ in fire() }
    }

    @ViewBuilder
    private var ring: some View {
        let scale = Echo.echoScale(progress)
        let circle = Circle()
            .stroke(Theme.accent, lineWidth: Echo.ringWidth / CGFloat(scale))
            .scaleEffect(scale)
            .opacity(Echo.echoOpacity(progress))
        // без `clip` оверлей не режется (как раньше); с `clip` — не дальше рамки значка + поле
        Group {
            if let clip {
                circle.clipShape(Circle().inset(by: -clip))
            } else {
                circle
            }
        }
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }

    @MainActor
    private func fire() {
        // выключено или «меньше движения» — триггер меняется, эха нет
        guard enabled, !reduceMotion else { return }
        var still = Transaction()
        still.disablesAnimations = true
        withTransaction(still) { progress = 0 }
        // следующий проход: кадр с прогрессом 0 успевает нарисоваться, потом ход до 1
        Task { @MainActor in
            await Task.yield()
            withAnimation(.easeOut(duration: Echo.echoDuration)) { progress = 1 }
        }
    }
}

extension View {
    /// Эхо от этого значка / кнопки при каждой смене `value` (счётчик, выбранная вкладка, флаг лайка).
    /// `enabled` — настройка «Анимации»: выключено — кольца нет, а `value` можно менять без ложного эха.
    /// `clip` — на сколько pt за рамку кольцо может выйти (круглая обрезка); nil — не режется.
    func echoPulse<Value: Equatable>(on value: Value, enabled: Bool = true, clip: CGFloat? = nil) -> some View {
        modifier(EchoPulse(trigger: value, enabled: enabled, clip: clip))
    }
}

// MARK: - Расходящиеся кольца плеера

/// Кольца за обложкой, пока играет: 3 штуки, период 2,4 с. На паузе стоят на месте. Рамка вьюхи — квадрат
/// `coverSide × 1,2` (дальше кольца не уходят), по центру обложки; кладётся в `.background { … }` обложки.
/// «Меньше движения» — не рисуется. `cornerRadius` nil — круги (обложка-«пластинка»); число — скруглённые квадраты
/// (квадратная обложка): размер side×scale, радиус растёт вместе с ним.
struct EchoRings: View {
    let playing: Bool
    let coverSide: CGFloat
    let cornerRadius: CGFloat?

    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var clock: EchoClock

    init(playing: Bool, coverSide: CGFloat, cornerRadius: CGFloat? = nil) {
        self.playing = playing
        self.coverSide = coverSide
        self.cornerRadius = cornerRadius
        _clock = State(initialValue: EchoClock(playing: playing, now: Date.timeIntervalSinceReferenceDate))
    }

    var body: some View {
        let extent = coverSide * CGFloat(Echo.ringScaleMax)
        Group {
            if !reduceMotion {
                TimelineView(.animation(minimumInterval: 1.0 / 30, paused: !playing)) { context in
                    ringsCanvas(time: clock.time(now: context.date.timeIntervalSinceReferenceDate))
                }
            }
        }
        .frame(width: extent, height: extent)
        .onChange(of: playing) { _, isPlaying in
            clock.set(playing: isPlaying, now: Date.timeIntervalSinceReferenceDate)
        }
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }

    private func ringsCanvas(time: Double) -> some View {
        let color = Theme.accent
        let side = Double(coverSide)
        let radius = cornerRadius.map(Double.init)
        return Canvas { ctx, size in
            let center = CGPoint(x: size.width / 2, y: size.height / 2)
            for i in 0..<Echo.ringCount {
                let t = Echo.ringPhase(time: time, index: i)
                let scale = Echo.ringScale(t)
                let d = side * scale
                let rect = CGRect(x: center.x - d / 2, y: center.y - d / 2, width: d, height: d)
                let path: Path
                if let radius {
                    path = Path(roundedRect: rect, cornerRadius: radius * scale, style: .continuous)
                } else {
                    path = Path(ellipseIn: rect)
                }
                ctx.stroke(path, with: .color(color.opacity(Echo.ringOpacity(t))), lineWidth: Echo.ringWidth)
            }
        }
    }
}

// MARK: - Глубина

/// Фон корневых экранов поверх `Theme.background`: сверху оттенок обложки (`Theme.tint` 0,18 → 0 к 60 % высоты) и
/// 3 изобаты (линии равной глубины), свои для каждого зерна. Смена зерна — кроссфейд 450 мс. Низ прозрачный.
struct DepthBackdrop: View {
    let seed: UInt64

    var body: some View {
        let tint = Theme.tint
        let ink = Theme.text.opacity(Theme.isLight ? Echo.isobathOpacityLight : Echo.isobathOpacityDark)
        let shape = seed
        ZStack {
            LinearGradient(
                stops: [
                    .init(color: tint.opacity(Echo.depthTint), location: 0),
                    .init(color: tint.opacity(0), location: Echo.depthFade),
                ],
                startPoint: .top, endPoint: .bottom)
            Canvas { ctx, size in
                for i in 0..<Echo.isobathCount {
                    let points = Echo.isobath(seed: shape, index: i, width: Double(size.width), height: Double(size.height))
                    guard let first = points.first else { continue }
                    var path = Path()
                    path.move(to: first)
                    for p in points.dropFirst() { path.addLine(to: p) }
                    ctx.stroke(path, with: .color(ink), lineWidth: Echo.isobathWidth)
                }
            }
            .id(seed)
            .transition(.opacity)
        }
        .animation(Motion.settle, value: seed)
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }
}
