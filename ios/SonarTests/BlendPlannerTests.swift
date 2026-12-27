import XCTest
@testable import Sonar

// Планировщик сведения (docs/BLEND.md §7, §14) — порт `planner.test.ts`, менять — в обоих местах: детерминизм,
// выбранный вид без синка остаётся собой, срез не больше настройки, A доигрывает до конца файла, топ-8 без повторов.

final class BlendPlannerTests: XCTestCase {
    private typealias F = BlendFixtures

    private struct PlanID: Hashable {
        var kind: BlendKind
        var outMs: Double
        var inMs: Double
    }

    private func plan(_ a: BlendAnalysis, _ b: BlendAnalysis, _ opts: PlanOpts = F.opts) -> [TransitionPlan] {
        BlendPlanner.plan(a, b, opts: opts)
    }

    func testOnlyHighAttacksYieldToVoice() {
        let a = F.track("sc:a", bpm: 120)
        var b = F.track("ym:b", bpm: 120)
        b.bars.highAttack = b.bars.energy.map { _ in 0.8 }
        b.bars.energy = b.bars.energy.map { _ in 0.8 }
        b.bars.onsets = b.bars.energy
        var raw = F.planOf(.smooth)
        raw.bars = 8
        raw.inAtBar = 0
        raw.inMs = 0
        raw.outMs = 104000
        raw.sync = false
        var opts = F.opts
        opts.vocalsA = .init(confidence: 0.9, spans: [.init(startMs: 113000, endMs: 116000, role: .main)])
        let result = BlendPlanner.protectVoice(raw, a, b, opts)
        XCTAssertNil(result.highTrimA)
        XCTAssertEqual(result.highTrimB?[20], -4.5)
        for hz in [22050.0, 24000.0] {
            let dry = BlendMix.curvesFor(raw, nyquist: hz)
            let wet = BlendMix.curvesFor(result, nyquist: hz)
            let base = BlendMix.paramsAt(dry, bar: 5)
            let line = BlendMix.paramsAt(wet, bar: 5)
            XCTAssertEqual(base.b.high - 4.5, line.b.high, accuracy: 1e-6)
            XCTAssertEqual(base.b.mid, line.b.mid)
            XCTAssertEqual(BlendMix.paramsAt(wet, bar: 8).b.high, 0)
        }
        opts.vocalsA?.confidence = 0.5
        XCTAssertNil(BlendPlanner.protectVoice(raw, a, b, opts).highTrimB)
    }

    func testLongTransitionWithoutReliableGrid() throws {
        var a = F.track("sc:a", bpm: 120, gridStable: false)
        a.version = 2
        a.localLufs = Array(repeating: -30, count: 134)
        var b = a
        b.ref = "ym:b"
        b.localLufs?[8] = -24
        var opts = F.opts
        opts.timing = .auto
        opts.cutSec = 0
        let p = try XCTUnwrap(plan(a, b, opts).first { $0.ambientTrim != nil })
        XCTAssertFalse(p.sync)
        var raw = F.planOf(.smooth)
        raw.sync = false
        raw.bars = 8
        raw.tempoA = 120
        raw.tempoB = 120
        raw.inMs = 0
        raw.inAtBar = 0
        raw.outMs = 104000
        raw.endAMs = 120000
        raw.gainDb = 0
        let mix = BlendMix.curvesFor(BlendPlanner.balanceAmbient(raw, a, b), nyquist: 24000)
        let v = BlendMix.paramsAt(mix, bar: 4)
        XCTAssertEqual(v.a.gain * v.a.gain + pow(10.0, 0.6) * v.b.gain * v.b.gain, 1, accuracy: 0.001)
        XCTAssertEqual(BlendMix.paramsAt(mix, bar: 8).b.gain, 1)
        b.localLufs = nil
        XCTAssertNil(BlendPlanner.balanceAmbient(raw, a, b).ambientTrim)
    }

    func testLastLineProtectsMidBandUntilEnd() throws {
        var a = F.track("sc:a", energy: 0.15)
        var b = F.track("ym:b", energy: 0.15)
        a.version = 2
        b.version = 2
        var opts = F.opts
        opts.timing = .auto
        opts.cutSec = 0
        opts.vocalsA = .init(confidence: 0.9, spans: [.init(startMs: a.endMs - 7200, endMs: a.endMs - 2500, role: .main)])
        opts.vocalsB = .init(confidence: 0.9, spans: [.init(startMs: 29000, endMs: 32000, role: .main)])
        let v = try XCTUnwrap(plan(a, b, opts).first { $0.phraseEndBar != nil })
        let end = try XCTUnwrap(v.phraseEndBar)
        let curves = BlendMix.curvesFor(v, nyquist: 22050)
        let line = BlendMix.paramsAt(curves, bar: end)
        XCTAssertEqual(line.a.mid, 0)
        XCTAssertEqual(line.b.mid, -18)
        XCTAssertEqual(BlendMix.paramsAt(curves, bar: end + 0.25).b.mid, 0)
        opts.vocalsA?.confidence = 0.3
        XCTAssertFalse(plan(a, b, opts).contains { $0.phraseEndBar != nil })
    }

    func testPauseComesOnlyFromRecording() throws {
        var a = F.track("sc:a", energy: 0.8)
        var b = F.track("ym:b", energy: 0.85)
        a.version = 2
        b.version = 2
        b.phrases = [.init(bar: 0, kind: .drop)]
        var opts = F.opts
        opts.timing = .auto
        opts.cutSec = 0
        XCTAssertFalse(plan(a, b, opts).contains { $0.naturalBreak == true })
        a.bars.energy[63] = 0.02
        let v = try XCTUnwrap(plan(a, b, opts).first { $0.naturalBreak == true })
        let curves = BlendMix.curvesFor(v, nyquist: 24000)
        XCTAssertNil(curves.a[.echoSend])
        XCTAssertNil(curves.a[.feedback])
        XCTAssertEqual(BlendMix.paramsAt(curves, bar: Double(v.bars) - 0.5).a.gain, 1)
    }

    func testLengthBarsWholeBarsTwoToThirtyTwo() {
        XCTAssertEqual(BlendPlanner.lengthBars(15, tempo: 128), 8)
        XCTAssertEqual(BlendPlanner.lengthBars(30, tempo: 128), 16)
        XCTAssertEqual(BlendPlanner.lengthBars(1, tempo: 128), 2)
        XCTAssertEqual(BlendPlanner.lengthBars(120, tempo: 128), 32)
    }

    func testShortNormLongDifferAtAnyTempo() {
        for bpm in [60.0, 70, 93, 128, 145, 174] {
            let bars = BlendPrefs.lengths.map { BlendPlanner.lengthBars($0, tempo: bpm) }
            XCTAssertLessThan(bars[0], bars[1], "\(bpm)")
            XCTAssertLessThan(bars[1], bars[2], "\(bpm)")
        }
    }

    func testLengthChangesEveryKind() {
        for kind in BlendKind.allCases {
            let bars = BlendPrefs.lengths.map { BlendPlanner.shapeOf(kind, base: BlendPlanner.lengthBars($0, tempo: 145)).bars }
            XCTAssertLessThan(bars[0], bars[2], "\(kind)")
        }
    }

    func testAutoWithoutSyncFilterEchoSmooth() {
        XCTAssertEqual(BlendPlanner.kindsFor(.auto, syncOk: true), [.bass, .filter, .echo, .smooth, .drop])
        XCTAssertEqual(BlendPlanner.kindsFor(.auto, syncOk: false), [.filter, .echo, .smooth])
    }

    func testManualKindAlwaysItself() {
        for kind in BlendKind.allCases {
            guard let type = BlendType(rawValue: kind.rawValue) else { return XCTFail("\(kind)") }
            XCTAssertEqual(BlendPlanner.kindsFor(type, syncOk: false), [kind])
            XCTAssertEqual(BlendPlanner.kindsFor(type, syncOk: true), [kind])
        }
    }

    func testDeterministic() {
        let a = F.track("sc:a")
        let b = F.track("ym:b", key: 7)
        XCTAssertEqual(plan(a, b), plan(a, b))
    }

    func testAtMostEightUniqueBestFirst() {
        let plans = plan(F.track("sc:a"), F.track("ym:b"))
        XCTAssertGreaterThan(plans.count, 0)
        XCTAssertLessThanOrEqual(plans.count, BlendPlanner.topPlans)
        XCTAssertEqual(Set(plans.map { PlanID(kind: $0.kind, outMs: $0.outMs, inMs: $0.inMs) }).count, plans.count)
        for i in plans.indices.dropFirst() { XCTAssertGreaterThanOrEqual(plans[i - 1].score, plans[i].score) }
        for p in plans {
            XCTAssertGreaterThanOrEqual(p.score, 0)
            XCTAssertLessThanOrEqual(p.score, 1)
        }
    }

    func testSameTempoAndKeySyncsWithoutShift() throws {
        let best = try XCTUnwrap(plan(F.track("sc:a"), F.track("ym:b")).first)
        XCTAssertTrue(best.sync)
        XCTAssertEqual(best.shift, 0)
        XCTAssertEqual(best.parts[.tempo] ?? -1, 1)
        XCTAssertEqual(best.beatRatio, 1)
    }

    func testTempoOutOfToleranceKeepsChosenKindWithoutSync() throws {
        let a = F.track("sc:a", bpm: 145)
        let b = F.track("ym:b", bpm: 93)
        for type in [BlendType.bass, .filter, .drop, .echo] {
            let manual = plan(a, b, F.opts { $0.type = type })
            XCTAssertGreaterThan(manual.count, 0, "\(type)")
            XCTAssertTrue(manual.allSatisfy { $0.kind == type.kind && !$0.sync }, "\(type)")
        }
        let auto = plan(a, b)
        XCTAssertEqual(try XCTUnwrap(auto.first).kind, .filter)
        XCTAssertTrue(auto.allSatisfy { !$0.sync })
    }

    func testBassSwapLooksForBDrop() throws {
        let base = F.track("ym:b")
        func with(_ phrases: [BlendPhrase]) -> BlendAnalysis {
            var t = base
            t.phrases = phrases
            return t
        }
        let b = with([BlendPhrase(bar: 0, kind: .body), BlendPhrase(bar: 8, kind: .drop)])
        let noDrop = with([BlendPhrase(bar: 0, kind: .body)])
        let opts = F.opts { $0.type = .bass; $0.lengthSec = 15; $0.cutSec = 20 }
        // 8 тактов, свап на 4-м: вход на 4-м такте B — басы меняются ровно на дропе (8-й)
        func onDrop(_ t: BlendAnalysis) -> TransitionPlan? { plan(F.track("sc:a"), t, opts).first { $0.inMs == 4 * 1875 } }
        let hit = try XCTUnwrap(onDrop(b))
        XCTAssertGreaterThan(hit.parts[.phrases] ?? 0, onDrop(noDrop)?.parts[.phrases] ?? 0)
    }

    func testAPlaysItsPartBeforeFileEnds() {
        // музыка до самого конца файла — такт «за концом музыки» вышел бы за файл
        let a = F.track("sc:a", tailMs: 0)
        for type in BlendType.allCases {
            for p in plan(a, F.track("ym:b"), F.opts { $0.type = type; $0.cutSec = 20 }) {
                let silentMs = p.endAMs + (p.kind == .echo ? BlendPlanner.echoDryFadeBars * 1875 : 0)
                XCTAssertLessThanOrEqual(silentMs, a.durationMs - 300, "\(type)")
            }
        }
    }

    func testWiderCutCanLeaveBeforeOutro() {
        let a = F.track("sc:a", nBars: 64)
        let b = F.track("ym:b")
        let outro = 48.0 * 1875
        let narrow = plan(a, b, F.opts { $0.type = .filter; $0.cutSec = 8 })
        let wide = plan(a, b, F.opts { $0.type = .filter; $0.cutSec = 45 })
        XCTAssertFalse(narrow.contains { $0.endAMs == outro })
        XCTAssertTrue(wide.contains { $0.endAMs == outro })
    }

    func testUnstableGridNeverSyncs() throws {
        let plans = plan(F.track("sc:a"), F.track("ym:b", gridStable: false))
        XCTAssertGreaterThan(plans.count, 0)
        XCTAssertFalse(plans.contains { $0.sync })
        let filter = try XCTUnwrap(plan(F.track("sc:a", gridStable: false), F.track("ym:b"), F.opts { $0.type = .filter }).first)
        XCTAssertEqual(filter.kind, .filter)
        XCTAssertFalse(filter.sync)
    }

    func testHalfTempoBSyncsInDoubleGrid() throws {
        let best = try XCTUnwrap(plan(F.track("sc:a", bpm: 128), F.track("ym:b", bpm: 64)).first)
        XCTAssertEqual(best.beatRatio, 0.5)
        XCTAssertTrue(best.sync)
    }

    func testCutNeverExceedsSetting() {
        for cutSec in [0.0, 4, 8, 20] {
            let plans = plan(F.track("sc:a"), F.track("ym:b"), F.opts { $0.cutSec = cutSec })
            XCTAssertGreaterThan(plans.count, 0)
            for p in plans {
                XCTAssertLessThanOrEqual(p.cutOutMs, cutSec * 1000)
                XCTAssertLessThanOrEqual(p.cutInMs, cutSec * 1000)
            }
        }
    }

    func testEchoBuildsTwoBarsThenBWithoutSync() {
        XCTAssertEqual(BlendPlanner.shapeOf(.echo, base: 4).inAtBar, 1)
        let plans = plan(F.track("sc:a"), F.track("ym:b"), F.opts { $0.type = .echo })
        XCTAssertGreaterThan(plans.count, 0)
        for p in plans {
            XCTAssertEqual(p.kind, .echo)
            XCTAssertEqual(p.inAtBar, 2)
            XCTAssertFalse(p.sync)
            XCTAssertGreaterThan(p.endAMs, p.outMs)
        }
    }

    func testGainMatchesAWithinNineDb() throws {
        let six = try XCTUnwrap(plan(F.track("sc:a", loudness: -8), F.track("ym:b", loudness: -14)).first)
        XCTAssertEqual(six.gainDb, 6)
        let capped = try XCTUnwrap(plan(F.track("sc:a", loudness: -4), F.track("ym:b", loudness: -30)).first)
        XCTAssertEqual(capped.gainDb, 9)
        let silent = try XCTUnwrap(plan(F.track("sc:a", loudness: -80), F.track("ym:b")).first)
        XCTAssertEqual(silent.gainDb, 0)
    }

    func testIncompatibleKeyWithoutShiftLosesBassSwap() throws {
        let a = F.track("sc:a", key: 0)
        let b = F.track("ym:b", key: 1)
        let free = try XCTUnwrap(plan(a, b, F.opts { $0.type = .bass }).first)
        let locked = try XCTUnwrap(plan(a, b, F.opts { $0.type = .bass; $0.keyShift = false }).first)
        XCTAssertEqual(free.shift, -1)
        XCTAssertEqual(locked.shift, 0)
        XCTAssertLessThan(locked.score, free.score)
    }

    func testDislikeLowersKindScore() throws {
        let a = F.track("sc:a")
        let b = F.track("ym:b")
        let plain = try XCTUnwrap(plan(a, b, F.opts { $0.type = .echo }).first)
        let disliked = try XCTUnwrap(plan(a, b, F.opts { $0.type = .echo; $0.ratings = [.echo: -1] }).first)
        XCTAssertLessThan(disliked.score, plain.score)
        XCTAssertEqual(disliked.parts[.rating] ?? -1, 0)
    }

    func testBrokenTempoOrRateGivesNothing() {
        XCTAssertEqual(plan(F.track("sc:a", bpm: 0), F.track("ym:b")), [])
        XCTAssertEqual(plan(F.track("sc:a"), F.track("ym:b"), F.opts { $0.rateB = 0 }), [])
    }
}

// Условия совпадают с planner.test.ts. Эти же случаи запускаются в Swift без симулятора.
enum BlendArrangementChecks {
    static func run() -> [(String, Bool)] {
        var checks = [(String, Bool)]()
        func check(_ title: String, _ value: Bool) { checks.append((title, value)) }
        func dense(_ ref: String, _ bpm: Double) -> BlendAnalysis {
            var track = BlendFixtures.track(ref, bpm: bpm, energy: 0.85)
            track.bars.low = track.bars.energy
            track.bars.onsets = track.bars.energy
            return track
        }
        let automatic = BlendFixtures.opts { $0.timing = .auto; $0.lengthSec = 10 }
        let a = dense("a", 100)
        var b = dense("b", 71)
        let plan = BlendPlanner.plan(a, b, opts: automatic).first
        check("100→71, разные сетки", plan?.kind == .filter && plan?.sync == false)
        if let plan {
            check("сокращено только наложение", plan.inAtBar == plan.bars - 1)
            let curves = BlendMix.curvesFor(plan, nyquist: 24_000)
            let cue = Double(plan.inAtBar)
            check("фильтр открыт на входе B", BlendTimeline.deckValue(curves, side: .a, .hpHz, bar: cue) == 150)
            check("низ A ослаблен до атаки", BlendTimeline.deckValue(curves, side: .a, .low, bar: cue) == -16)
            check("атака B за 45 мс", BlendTimeline.deckValue(curves, side: .b, .gain, bar: cue + 0.045 * plan.tempoA / 240) == 1)
            check("громкость B за долю", BlendTimeline.deckValue(curves, side: .b, .gain, bar: cue + 0.25) == 1)
        }
        var manual = automatic
        manual.type = .filter
        check("ручной фильтр", BlendPlanner.plan(a, b, opts: manual).first?.inAtBar == 0)
        b.bars.low = b.bars.low.map { _ in 0.05 }
        check("тихое интро", BlendPlanner.plan(a, b, opts: automatic).allSatisfy { $0.kind != .filter || $0.inAtBar == 0 })
        let left = BlendFixtures.track("a"), right = BlendFixtures.track("b")
        var voice = automatic
        voice.rateB = 0.98
        voice.vocalsA = .init(confidence: 0.9, spans: [.init(startMs: 90_000, endMs: left.endMs, role: .main)])
        voice.vocalsB = .init(confidence: 0.9, spans: [.init(startMs: 100, endMs: 2600, role: .main)])
        let vocalPlans = BlendPlanner.plan(left, right, opts: voice)
        check("сохранено первое слово B", !vocalPlans.isEmpty && vocalPlans.allSatisfy { $0.inMs <= 100 })
        var pickup = right
        pickup.firstBeatMs = 370
        pickup.downbeat = 1
        var unmarked = dense("b", 100)
        unmarked.version = 2
        unmarked.bars.mid = unmarked.bars.mid.map { _ in 0.93 }
        unmarked.firstBeatMs = 370
        unmarked.downbeat = 1
        let intro = BlendPlanner.plan(a, unmarked, opts: automatic)
        check("TRIAL03 сохраняет затакт и без разметки", !intro.isEmpty && intro.allSatisfy {
            $0.inMs == 0 && $0.vocalPickup == true && !$0.sync
        })
        unmarked.bars.mid[0] = 0.05
        check("тихая середина не подтверждает затакт", !BlendPair(a, unmarked, opts: automatic).vocalPickup)
        var early = voice
        for cut in [0.0, 8.0] {
            early.cutSec = cut
            let plans = BlendPlanner.plan(left, pickup, opts: early)
            check("слово раньше первой сильной доли", !plans.isEmpty && plans.allSatisfy {
                $0.inMs == 0 && !$0.sync && $0.kind == .filter && $0.inAtBar == $0.bars - 1
            })
        }
        check("штраф за наложение голосов", vocalPlans.contains { ($0.parts[.vocal] ?? 1) < 1 })
        if let candidate = vocalPlans.first(where: { ($0.parts[.vocal] ?? 1) < 1 }) {
            voice.heldTempo = true
            let foreground = BlendPlanner.vocalOverlap(candidate, BlendPair(left, right, opts: voice))
            voice.vocalsB?.spans[0].role = .adlib
            let backing = BlendPlanner.vocalOverlap(candidate, BlendPair(left, right, opts: voice))
            check("бэк-вокал имеет меньший вес на ровном темпе", foreground > 0 && abs(backing * 4 - foreground) < 1e-9)
            voice.vocalsB?.spans[0].role = .main
        }
        var fallback = voice
        fallback.timing = .cutLimit
        check("запасной выбор сохраняет первое слово", BlendPlanner.plan(left, right, opts: fallback).allSatisfy { $0.inMs <= 100 })
        voice.vocalsB?.confidence = 0.2
        let uncertain = BlendPlanner.plan(left, right, opts: voice)
        voice.vocalsB = nil
        check("при низкой уверенности остаётся спектр", uncertain == BlendPlanner.plan(left, right, opts: voice))
        var late = dense("b", 126)
        for i in 0..<8 { late.bars.low[i] = 0.04 }
        var bass = automatic
        bass.lengthSec = 22
        bass.cutSec = 0
        let swap = BlendPlanner.plan(dense("a", 128), late, opts: bass).first { $0.kind == .bass }
        check("128→126, низ после восьмого такта", swap?.bars == 12 && swap?.bassSwapBar == 8)
        if let swap {
            let curves = BlendMix.curvesFor(swap, nyquist: 24_000)
            check("A сохраняет бас до входа B", BlendTimeline.deckValue(curves, side: .a, .low, bar: 7) == 0)
            check("бас B после передачи", BlendTimeline.deckValue(curves, side: .b, .low, bar: 8.1) == 0)
        }
        return checks
    }
}

extension BlendPlannerTests {
    func testAutomaticArrangementAcrossDecks() {
        for (title, ok) in BlendArrangementChecks.run() { XCTAssertTrue(ok, title) }
    }

    func testAcousticRegionsCannotSetWordBoundaries() {
        var track = BlendFixtures.track("v", bpm: 120, nBars: 8)
        track.bars.mid = [0.9, 0.9, 0.3, 0.94, 0.1, 0.8, 0.8, 0.9]
        track.bars.low = [0.1, 0.1, 0.1, 0.1, 0.1, 0.2, 0.2, 0.89]
        track.bars.onsets = Array(repeating: 0.4, count: 8)
        XCTAssertTrue(BlendPlanner.acousticSpans(track).isEmpty)
        track.version = 2
        track.startMs = 130
        let pair = BlendPair(track, track, opts: BlendFixtures.opts { $0.timing = .auto })
        XCTAssertEqual(pair.voiceA.spans.map(\.startMs), [130, 10_000])
        XCTAssertEqual(pair.voiceB.spans.map(\.endMs), [4_000, 14_000])
        XCTAssertEqual(pair.voiceWeight, 0.16, accuracy: 1e-8)
        XCTAssertNil(pair.firstWord)
        XCTAssertEqual(pair.lastWordEnd, 0)
        XCTAssertFalse(pair.vocalPickup)
    }

    func testFirstWordAtOrJustAfterDownbeatGetsFastEntryEvenWithoutCut() throws {
        for (from, to) in [(120.0, 120.0), (100, 71), (71, 100)] {
            var a = F.track("a", bpm: from, nBars: 26, energy: 0.94)
            var b = F.track("b", bpm: to, nBars: 32, energy: 0.94)
            a.version = 2
            b.version = 2
            for (firstBeat, word) in [(0.0, 0.0), (370, 0), (370, 200), (370, 369), (370, 370), (370, 371)] {
                b.firstBeatMs = firstBeat
                let opts = F.opts {
                    $0.cutSec = 0
                    $0.timing = .auto
                    $0.vocalsB = .init(confidence: 0.9, spans: [.init(startMs: word, endMs: word + 1000, role: .main)])
                }
                let plans = plan(a, b, opts)
                let p = try XCTUnwrap(plans.first)
                XCTAssertTrue(plans.allSatisfy { $0.vocalPickup == true && $0.kind == .filter && !$0.sync && $0.inMs == 0 })
                let c = BlendMix.curvesFor(p, nyquist: 24_000)
                let cue = Double(p.inAtBar)
                let open = 0.015 * p.tempoA / 240
                XCTAssertEqual(BlendMix.paramsAt(c, bar: cue - 0.25).a.gain, 1)
                XCTAssertEqual(BlendMix.paramsAt(c, bar: cue).a.gain, 0.18, accuracy: 1e-10)
                XCTAssertEqual(BlendMix.paramsAt(c, bar: cue).a.hpHz, 150, accuracy: 1e-10)
                XCTAssertEqual(BlendMix.paramsAt(c, bar: cue + 0.25).a.gain, 0)
                XCTAssertEqual(BlendMix.paramsAt(c, bar: cue).b.gain, 0)
                XCTAssertEqual(BlendMix.paramsAt(c, bar: cue + open / 2).b.gain, sqrt(0.5), accuracy: 1e-10)
                XCTAssertEqual(BlendMix.paramsAt(c, bar: cue + open).b.gain, 1, accuracy: 1e-10)
                var sum = 0.0
                for ms in 0..<100 {
                    let gain = BlendMix.paramsAt(c, bar: cue + Double(ms) * p.tempoA / 240_000).b.gain
                    sum += gain * gain
                }
                XCTAssertGreaterThan(sqrt(sum / 100), 0.95)
            }
        }
    }

    func testPickupReservesWallTimeAndLeavesManualOrUncertainEntryAlone() throws {
        let a = F.track("a", bpm: 120)
        var b = F.track("b", bpm: 120)
        b.firstBeatMs = 5370
        b.startMs = 5000
        var opts = F.opts {
            $0.timing = .auto
            $0.vocalsB = .init(confidence: 0.9, spans: [.init(startMs: 5160, endMs: 7450, role: .main)])
        }
        for rate in [0.5, 1.0, 1.25, 2.0] {
            opts.rateB = rate
            let p = try XCTUnwrap(plan(a, b, opts).first)
            XCTAssertEqual(p.inMs, min(b.startMs, 5160 - 250 * rate))
            XCTAssertEqual(p.vocalPickup, true)
            XCTAssertEqual(try JSONDecoder().decode(TransitionPlan.self, from: JSONEncoder().encode(p)), p)
        }
        opts.rateB = 1
        opts.vocalsB?.spans[0].startMs = 5620
        let ordinary = try XCTUnwrap(plan(a, b, opts).first)
        XCTAssertNil(ordinary.vocalPickup)
        let legacy = try JSONEncoder().encode(ordinary)
        XCTAssertFalse(String(decoding: legacy, as: UTF8.self).contains("vocalPickup"))
        XCTAssertEqual(try JSONDecoder().decode(TransitionPlan.self, from: legacy), ordinary)
        opts.vocalsB?.spans[0].startMs = 5160
        for type in BlendType.allCases {
            opts.type = type
            if type == .auto { opts.vocalsB?.confidence = 0.2 }
            else { opts.vocalsB?.confidence = 0.9 }
            var other = opts
            other.vocalsB = nil
            XCTAssertEqual(plan(a, b, opts), plan(a, b, other))
        }
    }
}
