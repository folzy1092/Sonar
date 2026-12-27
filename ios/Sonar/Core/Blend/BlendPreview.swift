import Foundation

/// Положения в долях первой записи от исходного выхода A. Основной план не меняется.
/// Зеркало windows/src/player/blend/lanes.ts. Дробная длина живёт только в пробе B.
struct BlendPreview: Sendable, Hashable {
    enum Marker: CaseIterable { case start, end, swap }

    struct Marks: Codable, Hashable, Sendable {
        var start, end, swap: Double

        subscript(_ key: Marker) -> Double {
            get {
                switch key { case .start: start; case .end: end; case .swap: swap }
            }
            set {
                switch key { case .start: start = newValue; case .end: end = newValue; case .swap: swap = newValue }
            }
        }

        var whole: Bool { [start, end, swap].allSatisfy { $0.rounded() == $0 } }
    }

    struct Draft: Equatable {
        struct State: Equatable {
            var marks: Marks?
            var snap = true
        }
        private(set) var state = State()
        private(set) var previous: State?

        mutating func replace(_ value: Marks?, snap: Bool) {
            let next = State(marks: value, snap: snap)
            guard next != state else { return }
            previous = state
            state = next
        }

        mutating func undo() {
            if let previous { replace(previous.marks, snap: previous.snap) }
        }

        mutating func snap(_ on: Bool, in tool: BlendPreview) {
            var marks = state.marks
            if on, var rounded = marks {
                for key in tool.markers { rounded[key] = floor(rounded[key] + 0.5) }
                marks = rounded
            }
            replace(marks, snap: on)
        }

        mutating func set(_ key: Marker, to value: Double, in tool: BlendPreview) {
            guard value.isFinite, tool.markers.contains(key) else { return }
            var marks = state.marks ?? tool.original
            let step: Double = state.snap ? 1 : 1 / 64
            let bounds = tool.bounds(key, marks)
            marks[key] = min(bounds.upperBound, max(bounds.lowerBound, (value / step).rounded() * step))
            replace(marks, snap: state.snap)
        }
    }

    let plan: TransitionPlan
    let bpmA, bpmB, durationA, durationB: Double
    let stableA, stableB: Bool

    var beat: Double { 60_000 / bpmA }
    var markers: [Marker] { plan.kind == .bass ? [.start, .end, .swap] : [.start, .end] }
    private var end: Double { Double(plan.bars) * 4 }
    private var earliest: Double { max(-8, ceil((12000 * plan.tempoA / bpmA - plan.outMs) / beat)) }
    private var latest: Double { min(end + 8, floor((durationA - plan.outMs) / beat)) }
    var original: Marks { Marks(start: 0, end: end, swap: (plan.bassSwapBar ?? Double(plan.bars) / 2) * 4) }

    func ms(_ mark: Double) -> Double { plan.outMs + beat * mark }

    private var valid: Bool {
        (1...64).contains(plan.bars) && (0...plan.bars).contains(plan.inAtBar) &&
        [bpmA, bpmB, plan.tempoA, plan.tempoB, plan.beatRatio].allSatisfy({ $0.isFinite && $0 > 0 }) &&
        [durationA, durationB].allSatisfy({ (1...600000).contains($0) }) &&
        [plan.shift, plan.gainDb, plan.cutOutMs, original.swap].allSatisfy(\.isFinite) &&
        (0...durationA).contains(plan.outMs) && (plan.outMs...durationA).contains(plan.endAMs) &&
        (0...durationB).contains(plan.inMs)
    }

    var editable: Bool {
        valid && stableA && stableB && [.bass, .filter, .smooth].contains(plan.kind) &&
        plan.inAtBar == 0 && (2...32).contains(plan.bars) && earliest <= 0 && latest >= end &&
        (plan.kind != .bass || (1...(end - 1)).contains(original.swap))
    }

    func bounds(_ key: Marker, _ marks: Marks) -> ClosedRange<Double> {
        let limits: (Double, Double)
        switch key {
        case .start:
            limits = (earliest, min(8, marks.end - 4, plan.kind == .bass ? marks.swap - 1 : .infinity))
        case .end:
            limits = (max(end - 8, marks.start + 4, plan.kind == .bass ? marks.swap + 1 : 0), latest)
        case .swap:
            limits = (marks.start + 1, marks.end - 1)
        }
        return limits.0 <= limits.1 ? limits.0...limits.1 : 0...0
    }

    func allows(_ marks: Marks) -> Bool {
        guard editable, plan.kind == .bass || marks.swap == original.swap,
              [marks.start, marks.end, marks.swap].allSatisfy({ Int(exactly: $0 * 64) != nil }),
              marks.end - marks.start >= 4,
              plan.kind != .bass || (marks.swap >= marks.start + 1 && marks.swap <= marks.end - 1),
              marks.start >= earliest, marks.end <= latest else { return false }
        return markers.allSatisfy { bounds($0, marks).contains(marks[$0]) }
    }

    func clip(_ marks: Marks?) -> TransitionClip? {
        guard valid else { return nil }
        var variant = plan
        var bars: Double?
        if let marks {
            guard allows(marks) else { return nil }
            variant.outMs = ms(marks.start)
            variant.endAMs = ms(marks.end)
            variant.cutOutMs = max(0, plan.endAMs + plan.cutOutMs - variant.endAMs)
            variant.bassSwapBar = plan.kind == .bass ? (marks.swap - marks.start) / 4 : nil
            bars = (marks.end - marks.start) / 4
        }
        let curves = BlendMix.curvesFor(variant, nyquist: 12000, previewBars: bars)
        guard let result = try? TransitionClip(variant, curves: curves, bpmA: bpmA, bpmB: bpmB,
                                               barA: beat * 4, barB: 240000 / bpmB, previewBars: bars),
              marks == nil || (result.points.last?.secondMs ?? .infinity) <= durationB + 0.000_001 else { return nil }
        return result
    }
}
