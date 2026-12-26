import Foundation

/// Продолжительность одного прохода в порядке сета. Зеркало windows/src/player/blend/set-builder-time.ts.
/// На телефоне темп A держится весь переход, запасное наложение ограничивает Fades.overlapSpan.
enum SetLength: Int, CaseIterable, Sendable {
    case all = 0, twenty = 20, fortyFive = 45, ninety = 90
}

struct SetTimeTrack: Equatable, Sendable {
    let ref: String
    var durationMs: Double
    var analysis: BlendAnalysis?
    var rate: Double
    var linked = false
    var vocals: BlendVocalTiming?
    var available = true

    /// Отрывок потока не заменяет длительность целой записи. Те же пороги, что в truncated.ts.
    mutating func useFullAnalysis() {
        guard let a = analysis, a.ref == ref, a.durationMs.isFinite, a.durationMs > 0,
              durationMs < 60_000 || a.durationMs >= durationMs * 0.6 else {
            analysis = nil
            return
        }
        durationMs = a.durationMs
    }
}

struct TimedSet: Sendable {
    /// Длина базовой подборки без ручных точек. Снимок живёт только до закрытия шторки.
    struct Baseline: Sendable {
        let count: Int
        let curve: SetCurve
        let length: SetLength
        let settings: BlendSettings
        let crossfadeMs: Double
        let tracks: [SetTimeTrack]
        let slots: [Int]
        let pins: Set<Int>
    }

    let result: SetResult
    let durationMs: Double
    let remainingMs: Double
    let overlapMs: Double
    let skippedMs: Double
    let dryMs: Double
    let nextMs: Double?
    let fallbacks: Int
    let unknown: Int
    var baseline: Baseline?
    var tempoMs: Double { durationMs - dryMs + overlapMs + skippedMs }
}

enum SetBuilderTime {
    private struct Transition {
        let next: Double
        let delta: Double
        let overlap: Double
        let skipped: Double
    }

    private static func transition(_ left: SetTimeTrack, _ right: SetTimeTrack, cursor: Double,
                                   settings: BlendSettings) -> Transition? {
        guard let a = left.analysis, let b = right.analysis, a.durationMs >= BlendController.minTrackMs else { return nil }
        var opts = PlanOpts(type: settings.type, lengthSec: settings.lengthSec, cutSec: settings.cutSec,
                            tempoTolPct: settings.tempoTolPct, keyShift: settings.keyShift,
                            rateA: left.rate, rateB: right.rate, linkedA: left.linked, linkedB: right.linked,
                            ratings: settings.ratings, timing: settings.timing,
                            vocalsA: settings.timing == .cutLimit ? nil : left.vocals,
                            vocalsB: settings.timing == .auto ? right.vocals : nil, heldTempo: true)
        func firstPlan(_ options: PlanOpts) -> TransitionPlan? {
            BlendPlanner.plan(a, b, opts: options).first {
                BlendController.ahead($0, a, b, posMs: cursor, rateA: left.rate)
            }
        }
        var chosen = firstPlan(opts)
        if chosen == nil, settings.timing != .cutLimit, !Task.isCancelled {
            opts.timing = .cutLimit
            chosen = firstPlan(opts)
        }
        guard let plan = chosen, plan.outMs >= cursor else { return nil }
        // Передача наступает в конце сухой A. Хвост эха и уже прозвучавшее вступление B
        // не увеличивают время сета повторно.
        let end = BlendMix.curvesFor(plan, nyquist: 24_000).promoteBar
        let heard = BlendTimeline.plannedWallMs(plan, fromBar: 0, toBar: end, held: true)
        let overlap = BlendTimeline.plannedWallMs(plan, fromBar: Double(plan.inAtBar), toBar: end, held: true)
        let next = plan.sync ? BlendTimeline.expectedB(plan, b, bar: end) : plan.inMs + overlap * right.rate
        guard next >= 0, next < b.durationMs else { return nil }
        let skipped = max(0, a.durationMs - plan.outMs - end * BlendPlanner.barMs(a)) / left.rate + plan.inMs / right.rate
        let delta = heard - (a.durationMs - plan.outMs) / left.rate + (b.durationMs - next) / right.rate
        return Transition(next: next, delta: delta, overlap: overlap, skipped: skipped)
    }

    /// Сохраняем порядок G04, но не обрываем запись ради цели. После пропуска пересчитываем
    /// следующий стык относительно последнего принятого трека.
    static func build(_ tracks: [SetTimeTrack], curve: SetCurve, length: SetLength,
                      settings: BlendSettings, crossfadeMs: Double,
                      order: [Int]? = nil, preserveOccurrences: Bool = false,
                      energy: SetEnergy? = nil, pins: Set<Int> = [], previous: TimedSet.Baseline? = nil) -> TimedSet? {
        guard length != .all else { return nil }
        let target = Double(length.rawValue) * 60_000
        var seen = Set<String>()
        var pool = [Int: SetTimeTrack]()
        var unknown = 0
        for (slot, var track) in tracks.enumerated() {
            guard !Task.isCancelled else { return nil }
            guard track.available, preserveOccurrences || seen.insert(track.ref).inserted else { continue }
            track.useFullAnalysis()
            guard track.durationMs.isFinite, track.durationMs > 0, (0.5...2).contains(track.rate) else {
                unknown += 1
                continue
            }
            pool[slot] = track
        }
        guard !Task.isCancelled else { return nil }
        let input = tracks.enumerated().map { slot, track in
            let a = pool[slot]?.analysis
            return SetInput(ref: track.ref, bpm: a?.bpm, key: a?.key, loudness: a?.loudness)
        }
        let requested = order?.filter { pool[$0] != nil }
        let slots = requested ?? SetSlots.order(input, slots: pool.keys.sorted(), pins: [], curve: curve, rebuild: false)
        func duration(_ slots: [Int]) -> TimedSet? {
            // Замена и отмена передают только уже занятые места. Оставшиеся записи
            // нужны для прогноза превышения, но добавлять их в черновик нельзя.
            let shown = Set(slots)
            let hidden = pool.keys.filter { !shown.contains($0) }.sorted()
            return measure(input: input, pool: pool, slots: slots + hidden, allowed: slots.count, unknown: unknown,
                           target: target, settings: settings, crossfadeMs: crossfadeMs)
        }
        func basis(_ count: Int) -> TimedSet.Baseline {
            .init(count: count, curve: curve, length: length, settings: settings, crossfadeMs: crossfadeMs,
                  tracks: tracks, slots: slots, pins: pins)
        }
        guard let energy else {
            guard var result = duration(slots) else { return nil }
            result.baseline = basis(result.result.rows.count)
            return result
        }
        let baseline: TimedSet.Baseline
        if let previous, previous.curve == curve, previous.length == length, previous.settings == settings,
           previous.crossfadeMs == crossfadeMs, previous.slots == slots, previous.pins == pins, previous.tracks == tracks {
            baseline = previous
        } else {
            guard let standard = duration(slots) else { return nil }
            baseline = basis(standard.result.rows.count)
        }
        guard !Task.isCancelled else { return nil }
        // Даже при лимите на 20 минут последнее свободное место может занять трек из хвоста.
        let profile = SetEnergy.Profile(energy, input: input, count: baseline.count)
        let manual = SetSlots.order(input, slots: requested ?? pool.keys.sorted(), pins: pins,
                                    curve: curve, rebuild: false, profile: profile)
        guard var result = duration(manual) else { return nil }
        result.baseline = baseline
        return result
    }

    private static func measure(input: [SetInput], pool: [Int: SetTimeTrack], slots: [Int], allowed: Int, unknown: Int,
                                target: Double, settings: BlendSettings, crossfadeMs: Double) -> TimedSet? {
        let ranked = SetSlots.rank(input, slots: slots)
        var rows = [SetRow]()
        var previous: SetTimeTrack?
        var cursor = 0.0, total = 0.0, dry = 0.0, overlap = 0.0, skipped = 0.0
        var nextMs: Double?
        var fallbacks = 0
        for (index, row) in ranked.rows.enumerated() {
            guard !Task.isCancelled else { return nil }
            guard let slot = row.slot, let track = pool[slot] else { continue }
            let own = track.durationMs / track.rate
            let blend = previous.flatMap { transition($0, track, cursor: cursor, settings: settings) }
            var fallback = 0.0
            if blend == nil, let previous {
                let span = Fades.overlapSpan(seconds: crossfadeMs / 1000, outgoing: previous.durationMs / 1000,
                                             incoming: track.durationMs / 1000)
                fallback = min(span * 1000, (previous.durationMs - cursor) / previous.rate)
            }
            let delta = blend?.delta ?? own - fallback
            guard delta.isFinite, delta > 0 else { continue }
            if total + delta > target {
                nextMs = min(nextMs ?? .infinity, total + delta)
                continue
            }
            guard index < allowed else { continue }
            nextMs = nil
            let jump: Bool
            if let a = previous?.analysis, let b = track.analysis {
                jump = SetBuilder.isJump(bpmA: a.bpm, keyA: a.key, bpmB: b.bpm, keyB: b.key)
            } else {
                jump = false
            }
            rows.append(.init(ref: row.ref, bpm: row.bpm, key: row.key, analyzed: row.analyzed, jump: jump, slot: slot))
            if previous != nil && blend == nil { fallbacks += 1 }
            total += delta
            dry += own
            overlap += blend?.overlap ?? fallback
            skipped += blend?.skipped ?? 0
            cursor = blend?.next ?? fallback * track.rate
            previous = track
            if target - total < 1 { break }
        }
        guard !Task.isCancelled else { return nil }
        let result = SetResult(rows: rows, jumps: rows.filter(\.jump).count, analyzed: rows.filter(\.analyzed).count)
        return TimedSet(result: result, durationMs: total, remainingMs: target - total, overlapMs: overlap,
                        skippedMs: skipped, dryMs: dry, nextMs: nextMs, fallbacks: fallbacks, unknown: unknown)
    }
}
