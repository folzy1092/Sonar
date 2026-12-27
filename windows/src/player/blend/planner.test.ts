// Планировщик сведения (docs/BLEND.md §7, §14) на синтетическом анализе: детерминизм, откат на «Эхо» вне
// допуска темпа и без устойчивой сетки, срез не больше настройки, топ-8 без повторов.

import { acousticSpans, voiceContext, vocalOverlap } from './arrangement'
import pulseVectors from './pulse.fixture.json'
import { describe, expect, it } from 'vitest'
import type { BlendAnalysis } from './analysis'
import { BEATS_PER_BAR, phrasesOf, type Phrase } from './structure'
import { BLEND_KINDS, ECHO_DRY_FADE_BARS, kindsFor, lengthBars, plan, type PlanOpts, shapeOf, TOP_PLANS } from './planner'
import { curvesFor, paramsAt, tempoAt } from './curves'
import { plannedWallMs } from './controller.svelte'
import { preferForPair, type Issue } from './pair-feedback'
import type { TransitionPlan } from './planner'
import { BLEND_LENGTHS } from './settings'

interface TrackSpec {
  bpm?: number
  nBars?: number
  key?: number | null
  loudness?: number
  gridStable?: boolean
  energy?: number
  tailMs?: number
}

const PHRASES: Phrase[] = [
  { bar: 0, kind: 'intro' },
  { bar: 16, kind: 'body' },
  { bar: 32, kind: 'drop' },
  { bar: 48, kind: 'outro' },
]

function track(ref: string, s: TrackSpec = {}): BlendAnalysis {
  const bpm = s.bpm ?? 128
  const nBars = s.nBars ?? 64
  const beatMs = 60000 / bpm
  const endMs = nBars * BEATS_PER_BAR * beatMs
  const fill = (x: number) => Array.from({ length: nBars }, () => x)
  return {
    version: 1,
    ref,
    durationMs: endMs + (s.tailMs ?? 2000),
    startMs: 0,
    endMs,
    bpm,
    bpmConf: 0.9,
    beatMs,
    firstBeatMs: 0,
    downbeat: 0,
    gridStable: s.gridStable ?? true,
    key: s.key === undefined ? 0 : s.key,
    keyConf: 0.8,
    loudness: s.loudness ?? -10,
    bars: { energy: fill(s.energy ?? 0.5), low: fill(0.5), mid: fill(0.3), onsets: fill(0.5) },
    phrases: PHRASES.filter((p) => p.bar < nBars),
  }
}

const OPTS: PlanOpts = {
  type: 'auto',
  lengthSec: 16,
  cutSec: 8,
  tempoTolPct: 6,
  keyShift: true,
  rateA: 1,
  rateB: 1,
  linkedA: false,
  linkedB: false,
}

const idOf = (p: { kind: string; outMs: number; inMs: number }) => `${p.kind}:${p.outMs}:${p.inMs}`

describe('lengthBars', () => {
  it('секунды при темпе A → целые такты, 2…32', () => {
    expect(lengthBars(15, 128)).toBe(8)
    expect(lengthBars(30, 128)).toBe(16)
    expect(lengthBars(1, 128)).toBe(2)
    expect(lengthBars(120, 128)).toBe(32)
  })

  it('«Коротко · Норм · Длинно» дают разную длину при любом темпе', () => {
    for (const bpm of [60, 70, 93, 128, 145, 174]) {
      const [s, n, l] = BLEND_LENGTHS.map((sec) => lengthBars(sec, bpm))
      expect(s).toBeLessThan(n)
      expect(n).toBeLessThan(l)
    }
  })

  it('длина меняет каждый вид', () => {
    for (const kind of BLEND_KINDS) {
      const bars = BLEND_LENGTHS.map((sec) => shapeOf(kind, lengthBars(sec, 145)).bars)
      expect(bars[0]).toBeLessThan(bars[2])
    }
  })
})

describe('kindsFor', () => {
  it('«Авто» без синка — фильтр, эхо и плавный (бас-свап и дроп на двух сетках — каша)', () => {
    expect(kindsFor('auto', true)).toEqual(['bass', 'filter', 'echo', 'smooth', 'drop'])
    expect(kindsFor('auto', false)).toEqual(['filter', 'echo', 'smooth'])
  })

  it('ручной вид — всегда он, и без синка тоже', () => {
    for (const kind of BLEND_KINDS) {
      expect(kindsFor(kind, false)).toEqual([kind])
      expect(kindsFor(kind, true)).toEqual([kind])
    }
  })
})

describe('plan', () => {
  it('детерминирован: те же входы — тот же план', () => {
    const a = track('sc:a')
    const b = track('ym:b', { key: 7 })
    expect(plan(a, b, OPTS)).toEqual(plan(a, b, OPTS))
  })

  it('не больше восьми вариантов, без повторов, лучший первым', () => {
    const plans = plan(track('sc:a'), track('ym:b'), OPTS)
    expect(plans.length).toBeGreaterThan(0)
    expect(plans.length).toBeLessThanOrEqual(TOP_PLANS)
    expect(new Set(plans.map(idOf)).size).toBe(plans.length)
    for (let i = 1; i < plans.length; i++) expect(plans[i - 1].score).toBeGreaterThanOrEqual(plans[i].score)
    for (const p of plans) {
      expect(p.score).toBeGreaterThanOrEqual(0)
      expect(p.score).toBeLessThanOrEqual(1)
    }
  })

  it('тот же темп и тональность — синк, без сдвига тона', () => {
    const [best] = plan(track('sc:a'), track('ym:b'), OPTS)
    expect(best.sync).toBe(true)
    expect(best.shift).toBe(0)
    expect(best.parts.tempo).toBe(1)
    expect(best.beatRatio).toBe(1)
  })

  it('темп вне допуска: выбранный вид остаётся, но без синка; «Авто» берёт фильтр', () => {
    const a = track('sc:a', { bpm: 145 })
    const b = track('ym:b', { bpm: 93 })
    for (const type of ['bass', 'filter', 'drop', 'echo'] as const) {
      const manual = plan(a, b, { ...OPTS, type })
      expect(manual.length).toBeGreaterThan(0)
      expect(manual.every((p) => p.kind === type && !p.sync)).toBe(true)
    }
    const auto = plan(a, b, OPTS)
    expect(auto[0].kind).toBe('filter')
    expect(auto.every((p) => !p.sync)).toBe(true)
  })

  it('бас-свап ищет момент, где басы меняются на дропе B', () => {
    const b = { ...track('ym:b'), phrases: [{ bar: 0, kind: 'body' as const }, { bar: 8, kind: 'drop' as const }] }
    const noDrop = { ...b, phrases: [{ bar: 0, kind: 'body' as const }] }
    const opts = { ...OPTS, type: 'bass' as const, lengthSec: 15, cutSec: 20 }
    // 8 тактов, свап на 4-м: вход на 4-м такте B — басы меняются ровно на дропе (8-й)
    const onDrop = (bb: typeof b) => plan(track('sc:a'), bb, opts).find((p) => p.inMs === 4 * 1875)
    const hit = onDrop(b)
    expect(hit).toBeDefined()
    expect(hit!.parts.phrases).toBeGreaterThan(onDrop(noDrop)?.parts.phrases ?? 0)
  })

  it('A доигрывает свою часть перехода до конца файла: `ended` не оборвёт переход', () => {
    // музыка до самого конца файла — такт «за концом музыки» вышел бы за файл
    const a = track('sc:a', { tailMs: 0 })
    for (const type of ['auto', 'echo', 'bass', 'filter', 'smooth', 'drop'] as const) {
      for (const p of plan(a, track('ym:b'), { ...OPTS, type, cutSec: 20 })) {
        const silentMs = p.endAMs + (p.kind === 'echo' ? ECHO_DRY_FADE_BARS * 1875 : 0)
        expect(silentMs).toBeLessThanOrEqual(a.durationMs - 300)
      }
    }
  })

  it('шире «Можно срезать» — можно уйти до аутро A', () => {
    const a = track('sc:a', { nBars: 64 })
    const b = track('ym:b')
    const outro = 48 * 1875
    const narrow = plan(a, b, { ...OPTS, type: 'filter', cutSec: 8 })
    const wide = plan(a, b, { ...OPTS, type: 'filter', cutSec: 45 })
    expect(narrow.some((p) => p.endAMs === outro)).toBe(false)
    expect(wide.some((p) => p.endAMs === outro)).toBe(true)
  })

  it('неустойчивая сетка — ни одного плана с синком', () => {
    const plans = plan(track('sc:a'), track('ym:b', { gridStable: false }), OPTS)
    expect(plans.length).toBeGreaterThan(0)
    expect(plans.some((p) => p.sync)).toBe(false)
    const filter = plan(track('sc:a', { gridStable: false }), track('ym:b'), { ...OPTS, type: 'filter' })[0]
    expect(filter.kind).toBe('filter')
    expect(filter.sync).toBe(false)
  })

  it('половинный темп B сводится в двойной сетке', () => {
    const [best] = plan(track('sc:a', { bpm: 128 }), track('ym:b', { bpm: 64 }), OPTS)
    expect(best.beatRatio).toBe(0.5)
    expect(best.sync).toBe(true)
  })

  it('срез с конца A и начала B не больше настройки, при 0 — ничего не режем', () => {
    for (const cutSec of [0, 4, 8, 20]) {
      const plans = plan(track('sc:a'), track('ym:b'), { ...OPTS, cutSec })
      expect(plans.length).toBeGreaterThan(0)
      for (const p of plans) {
        expect(p.cutOutMs).toBeLessThanOrEqual(cutSec * 1000)
        expect(p.cutInMs).toBeLessThanOrEqual(cutSec * 1000)
      }
    }
  })

  it('«Эхо» набирается 2 такта (на коротком — 1), B входит после них, без синка', () => {
    expect(shapeOf('echo', 4).inAtBar).toBe(1)
    const plans = plan(track('sc:a'), track('ym:b'), { ...OPTS, type: 'echo' })
    expect(plans.length).toBeGreaterThan(0)
    for (const p of plans) {
      expect(p.kind).toBe('echo')
      expect(p.inAtBar).toBe(2)
      expect(p.sync).toBe(false)
      expect(p.endAMs).toBeGreaterThan(p.outMs)
    }
  })

  it('громкость B подгоняется под A, но не больше ±9 дБ', () => {
    expect(plan(track('sc:a', { loudness: -8 }), track('ym:b', { loudness: -14 }), OPTS)[0].gainDb).toBe(6)
    expect(plan(track('sc:a', { loudness: -4 }), track('ym:b', { loudness: -30 }), OPTS)[0].gainDb).toBe(9)
    expect(plan(track('sc:a', { loudness: -80 }), track('ym:b'), OPTS)[0].gainDb).toBe(0)
  })

  it('несовместимая тональность без права сдвига — бас-свап проигрывает', () => {
    const a = track('sc:a', { key: 0 })
    const b = track('ym:b', { key: 1 })
    const free = plan(a, b, { ...OPTS, type: 'bass' })[0]
    const locked = plan(a, b, { ...OPTS, type: 'bass', keyShift: false })[0]
    expect(free.shift).toBe(-1)
    expect(locked.shift).toBe(0)
    expect(locked.score).toBeLessThan(free.score)
  })

  it('👎 вида снижает его оценку', () => {
    const a = track('sc:a')
    const b = track('ym:b')
    const plain = plan(a, b, { ...OPTS, type: 'echo' })[0]
    const disliked = plan(a, b, { ...OPTS, type: 'echo', ratings: { echo: -1 } })[0]
    expect(disliked.score).toBeLessThan(plain.score)
    expect(disliked.parts.rating).toBe(0)
  })

  it('битый темп или скорость — пусто', () => {
    expect(plan(track('sc:a', { bpm: 0 }), track('ym:b'), OPTS)).toEqual([])
    expect(plan(track('sc:a'), track('ym:b'), { ...OPTS, rateB: 0 })).toEqual([])
  })
})

describe('transition timing', () => {
  const steadyB = () => track('sc:b', { bpm: 120, nBars: 120, energy: 0.8 })
  const aCoda = () => {
    const a = track('sc:a', { bpm: 120, nBars: 112, energy: 0.8, tailMs: 1000 })
    return { ...a, phrases: [...a.phrases, { bar: 80, kind: 'body' as const }] }
  }
  const cue = {
    confidence: 0.9,
    spans: [
      { startMs: 178_000, endMs: 180_000, role: 'main' as const },
      { startMs: 187_000, endMs: 187_350, role: 'adlib' as const },
    ],
  }

  it('prefers a stable, loud coda after the main vocals while obeying both cut caps', () => {
    const a = aCoda()
    const cut = 30
    const plans = plan(a, steadyB(), { ...OPTS, type: 'smooth', lengthSec: 8, cutSec: cut, timing: { mode: 'auto' }, vocalsA: cue })
    expect(plans[0]).toMatchObject({ timingReason: 'afterVocal', outMs: 184_000, endAMs: 200_000 })
    expect(plans.every((p) => p.cutInMs <= cut * 1000 && p.cutOutMs <= cut * 1000)).toBe(true)
  })

  it('does not presume an instrumental coda without confirmed vocals or with a later verse or drop', () => {
    const a = aCoda()
    const opts = { ...OPTS, type: 'smooth' as const, lengthSec: 8, cutSec: 30, timing: { mode: 'auto' as const } }
    const b = steadyB()
    const original = plan(a, b, { ...opts, timing: { mode: 'cutLimit' } })
    expect(plan(a, b, opts)).toEqual(original)
    expect(plan(a, b, { ...opts, vocalsA: { ...cue, confidence: 0.74 } })).toEqual(original)
    const verse = { ...cue, spans: [...cue.spans, { startMs: 213_000, endMs: 219_000, role: 'main' as const }] }
    expect(plan(a, b, { ...opts, vocalsA: verse })).toEqual(original)
    const drop = { ...a, phrases: [...a.phrases, { bar: 102, kind: 'drop' as const }] }
    expect(plan(drop, b, { ...opts, vocalsA: cue })).toEqual(plan(drop, b, { ...opts, timing: { mode: 'cutLimit' } }))
  })

  it('aims at the overlap start in playback time; the setting does not widen either cut cap', () => {
    const a = aCoda()
    const b = steadyB()
    const opts = { ...OPTS, type: 'smooth' as const, lengthSec: 8, cutSec: 10, rateA: 1.25, timing: { mode: 'startBefore' as const, seconds: 20.8 } }
    const plans = plan(a, b, opts)
    expect(plans[0]).toMatchObject({ timingReason: 'requestedStart', outMs: 198_000 })
    expect(plans.every((p) => p.cutInMs <= 10_000 && p.cutOutMs <= 10_000)).toBe(true)
    const unsteady = { ...a, gridStable: false }
    expect(plan(unsteady, b, opts)).toEqual(plan(unsteady, b, { ...opts, timing: { mode: 'cutLimit' } }))
  })

  it('does not prioritize an early fade handoff into a long beatless intro', () => {
    const a = aCoda()
    a.bars.low.splice(-8, 8, ...[0.45, 0.36, 0.33, 0.28, 0.23, 0.17, 0.11, 0.08])
    a.bars.onsets = [...a.bars.low]
    const b = steadyB()
    const opts = { ...OPTS, type: 'smooth' as const, lengthSec: 8, cutSec: 32, timing: { mode: 'auto' as const } }
    expect(plan(a, b, opts)[0].timingReason).toBe('beforeFade')
    b.bars.onsets.fill(0.01, 0, 30)
    b.bars.low.fill(0.01, 0, 30)
    expect(plan(a, b, opts)).toEqual(plan(a, b, { ...opts, timing: { mode: 'cutLimit' } }))
  })

  it('rejects invalid stored beat duration instead of looping forever', () => {
    expect(plan({ ...aCoda(), beatMs: 0 }, steadyB(), OPTS)).toEqual([])
    expect(plan({ ...aCoda(), durationMs: Infinity }, steadyB(), OPTS)).toEqual([])
  })
})

describe('Автоматическое сведение по общей шкале', () => {
  const opts = { ...OPTS, timing: { mode: 'auto' as const }, lengthSec: 10 }
  function dense(ref: string, bpm: number) {
    const a = track(ref, { bpm, energy: 0.85 })
    a.bars.low.fill(0.85)
    a.bars.onsets.fill(0.85)
    return a
  }

  it('D02 · совпадает с проходом по часам воспроизведения при разных cue, темпе и нормализации', () => {
    const base = plan(track('a'), track('b'), { ...opts, type:'smooth' })[0]
    for (const sync of [false, true]) for (const held of [false, true]) for (const gainDb of [-6, 0, 6]) {
      const p = { ...base, kind:'smooth' as const, bars:4, inAtBar:0, outMs:60_000, inMs:3200,
        tempoA:110, tempoB:sync ? 114 : 71, sync, beatRatio:1, gainDb }
      const curve = curvesFor(p, 24_000)
      const context = voiceContext([{startMs:62_320,endMs:65_740,role:'main'}],
        [{startMs:4300,endMs:7140,role:'main'}])
      // Независимый отсчёт с шагом в 1 мс. A записан в 100 BPM, B в 90 BPM.
      let a = p.outMs, b = p.inMs, seconds = 0
      while (a < p.outMs + 4 * 2400) {
        const at = (a - p.outMs) / 2400
        const bpm = held ? p.tempoA : (tempoAt(p, at) ?? p.tempoA)
        if (a >= 62320 && a < 65740 && b >= 4300 && b < 7140) {
          const level = paramsAt(curve, at)
          const trim = gainDb > 0 ? -gainDb * at / 4 : gainDb * (1 - at / 4)
          seconds += level.a.gain * level.b.gain * 10 ** (trim / 20) / 1000
        }
        a += bpm / 100
        b += (sync ? bpm : p.tempoB) / 90
      }
      const actual = vocalOverlap(p,context,2400,240000/90,held)
      expect(seconds).toBeGreaterThan(0)
      expect(Math.abs(actual - seconds)).toBeLessThan(0.003)
      expect(vocalOverlap({...p,inMs:7140},context,2400,240000/90,held)).toBe(0)
    }
  })

  it('C05 · середина даёт интервалы без права обрезать первые слова', () => {
    const t = track('v', { bpm:120, nBars:8 })
    t.startMs = 130
    t.bars.mid = [0.9, 0.9, 0.3, 0.94, 0.1, 0.8, 0.8, 0.9]
    t.bars.low = [0.1, 0.1, 0.1, 0.1, 0.1, 0.2, 0.2, 0.89]
    t.bars.onsets.fill(0.4)
    expect(acousticSpans(t)).toEqual([])
    t.version = 2
    expect(acousticSpans(t)).toEqual([
      {startMs:130, endMs:4000, role:'main'}, {startMs:10000, endMs:14000, role:'main'},
    ])
    const left = track('a'), right = track('b')
    for (const side of [left, right]) {
      side.version = 2
      side.bars.mid.fill(0.86)
      side.bars.low.fill(0.2)
    }
    const proposals = plan(left, right, opts)
    expect(proposals.some(p => p.sync && p.parts.vocal < 1)).toBe(true)
    expect(proposals.every(p => !p.vocalPickup && p.parts.vocal >= 0.84 - 1e-9)).toBe(true)
    const main = { confidence:0.9, spans:[{ startMs:0, endMs:left.endMs, role:'main' as const }] }
    expect(plan(left,right,{...opts,vocalsA:main}).some(p => p.parts.vocal < 0.84)).toBe(true)
  })

  it('100 → 71: плотные барабаны расходятся, тихое интро и ручной фильтр не сокращаются', () => {
    const a = dense('a', 100), b = dense('b', 71)
    const best = plan(a, b, opts)[0]
    expect(best.kind).toBe('filter')
    expect(best.sync).toBe(false)
    expect(best.inAtBar).toBe(best.bars - 1)
    const curves = curvesFor(best, 24_000)
    expect(paramsAt(curves, best.inAtBar).a.hpHz).toBeCloseTo(150)
    expect(paramsAt(curves, best.inAtBar).a.low).toBe(-16)
    expect(paramsAt(curves, best.inAtBar + 0.045 * best.tempoA / 240).b.gain).toBe(1)
    expect(paramsAt(curves, best.inAtBar + 0.25).a.gain).toBeCloseTo(0.18)
    expect(paramsAt(curves, best.inAtBar + 0.25).b.gain).toBe(1)
    expect(plan(a, b, { ...opts, type: 'filter' })[0].inAtBar).toBe(0)
    b.bars.low.fill(0.05)
    expect(plan(a, b, opts).every(p => p.kind !== 'filter' || !p.inAtBar)).toBe(true)
  })

  it('первое слово B ограничивает срез даже при смене темпа. При сомнительном тексте остаётся оценка mid', () => {
    const a = track('a'), b = track('b')
    const vocalsB = { confidence: 0.9, spans: [{ startMs: 100, endMs: 2600, role: 'main' as const }] }
    const vocalsA = { confidence: 0.9, spans: [{ startMs: 90_000, endMs: a.endMs, role: 'main' as const }] }
    const settings = { ...opts, vocalsA, vocalsB, rateB: 0.98 }
    const plans = plan(a, b, settings)
    expect(plans.length).toBeGreaterThan(0)
    expect(plans.every(p => p.inMs <= 100)).toBe(true)
    const late = plan(a, b, { ...settings, timing: { mode: 'cutLimit' } })
    expect(late.length).toBeGreaterThan(0)
    expect(late.every(p => p.inMs <= 100)).toBe(true)
    expect(plans.some(p => p.parts.vocal < 1)).toBe(true)
    const pickup = { ...b, firstBeatMs: 370, downbeat: 1 as const }
    for (const cutSec of [0, 8]) {
      const early = plan(a, pickup, { ...settings, cutSec })
      expect(early.length).toBeGreaterThan(0)
      expect(early.every(x => x.inMs === 0 && !x.sync && x.kind === 'filter' && x.inAtBar === x.bars - 1)).toBe(true)
    }
    const padded = { ...pickup, firstBeatMs: 5370, startMs: 5000 }
    const afterSilence = plan(a, padded, { ...settings, vocalsB: { confidence: .9, spans: [
      { startMs: 5160, endMs: 7450, role: 'main' as const },
    ] } })
    expect(afterSilence[0].inMs).toBe(4915)
    for (const startMs of [0, 369, 370, 371]) {
      const early = plan(a, { ...b, firstBeatMs:370 }, {
        ...settings, cutSec:0, vocalsB:{confidence:.95, spans:[{startMs,endMs:2400,role:'main'}]},
      })[0]
      expect(early.vocalPickup).toBe(true)
      const curves = curvesFor(early,24000), cue = early.inAtBar
      expect(paramsAt(curves,cue).a.gain).toBeCloseTo(.18)
      expect(paramsAt(curves,cue).b.gain).toBe(0)
      expect(paramsAt(curves,cue+.25).a.gain).toBe(0)
      expect(paramsAt(curves,cue+.015*early.tempoA/240).b.gain).toBe(1)
    }
    const manual = { ...settings, type:'filter' as const, cutSec:8 }
    expect(plan(a, pickup, manual)).toEqual(plan(a, pickup, {...manual, vocalsB:undefined}))

    expect(plan(a, b, { ...settings, vocalsB: { ...vocalsB, confidence: 0.2 } }))
      .toEqual(plan(a, b, { ...settings, vocalsB: undefined }))
  })

  it('TRIAL03 · плотный куплет и затакт, с разметкой и без неё', () => {
    const a = dense('a', 100), b = dense('b', 100)
    for (const t of [a, b]) {
      t.version = 2
      t.bars.mid.fill(.93)
    }
    b.firstBeatMs = 370
    b.downbeat = 1
    const left = [{ startMs:a.endMs-24_000, endMs:a.endMs-2200, role:'main' as const }]
    const right = [{ startMs:100, endMs:12_000, role:'main' as const }]
    const timing = { vocalsA:{confidence:.96,spans:left}, vocalsB:{confidence:.98,spans:right} }
    for (const timed of [true, false]) {
      const p = plan(a,b,{...opts, cutSec:8, ...(timed ? timing : {})})[0]
      expect(p).toBeDefined()
      const mix = curvesFor(p,24_000)
      const weighted = vocalOverlap(p,voiceContext(left,right),2400,2400)
      let measured = 0
      for (let ms = 0; ms < p.bars * 2400; ms++) {
        const at = ms / 2400
        const aMs = p.outMs + ms, bMs = p.inMs + (at - p.inAtBar) * 2400
        if (aMs >= left[0].startMs && aMs < left[0].endMs && bMs >= right[0].startMs && bMs < right[0].endMs) {
          const frame = paramsAt(mix,at)
          measured += frame.a.gain * frame.b.gain / 1000
        }
      }
      console.info('TRIAL03', { timed, measured, weighted, cutA:p.cutOutMs, cueB:p.inMs })
      expect(Math.abs(weighted - measured)).toBeLessThan(.04)
      expect(p.inMs).toBe(0)
      expect(paramsAt(mix,p.inAtBar+(right[0].startMs-p.inMs)/2400).b.gain).toBeGreaterThan(.9)
      expect(paramsAt(mix,(left[0].endMs-p.outMs)/2400).a.gain).toBeGreaterThan(.05)
    }
  })

  it('TRIAL04 · момент полной передачи низа относительно атаки на первой доле и после интро', () => {
    for (const adaptive of [false,true]) for (const entry of [0,8]) {
      const a = dense('a',128), b = dense('b',126)
      for (const t of [a,b]) {
        if (adaptive) {
          t.version = 2
          t.bars.kicks = t.bars.low.map(() => 0x1111)
        }
      }
      b.bars.kicks?.fill(0,0,entry)
      b.bars.low.fill(.04,0,entry)
      const p = plan(a,b,{...opts,lengthSec:22,cutSec:0}).find(x => x.kind === 'bass')!
      expect(p.sync).toBe(true)
      const target = Math.max(entry,p.bars/2)
      const template = curvesFor({...p,bassSwapBar:undefined},24_000)
      const guided = curvesFor(p,24_000)
      const errorMs = (mix: typeof guided) => {
        const full = mix.b.low?.find(k => k.v === 0)?.bar
        if (full === undefined) throw new Error('Низ B не открылся')
        return plannedWallMs(p,Math.min(full,target),Math.max(full,target),false)
      }
      console.info('TRIAL04', {adaptive,entry, template:errorMs(template), guided:errorMs(guided)})
      expect(errorMs(guided)).toBeLessThan(entry || adaptive ? .1 : 5)
      if (entry) {
        if (!adaptive) expect(errorMs(template)).toBeGreaterThan(3500)
        expect(paramsAt(guided,7.99).a.low).toBe(0)
      }
    }
  })

  it('128 → 126: при восьми тактах без низа бас A остаётся до девятого такта B', () => {
    const a = dense('a', 128), b = dense('b', 126)
    b.bars.low.fill(0.04, 0, 8)
    const plans = plan(a, b, { ...opts, lengthSec: 22, cutSec: 0 })
    const p = plans.find(t => t.kind === 'bass')!
    expect(p.bars).toBe(12)
    expect(p.bassSwapBar).toBe(8)
    const mix = curvesFor(p, 22_050)
    expect(paramsAt(mix, 7.9).a.low).toBe(0)
    expect(paramsAt(mix, 8.1).b.low).toBe(0)
    expect(paramsAt(mix, 8.1).a.low).toBe(-40)
  })
})

describe('F07 • влияние замечаний на варианты «Авто»', () => {
  const overlap = (p: TransitionPlan) => plannedWallMs(p, p.inAtBar, curvesFor(p, 24_000).promoteBar, false)
  function example(reason: Issue, energy = 0.5, bpm = 128, mid = 0.3) {
    const a = track('a', { energy }), b = track('b', { energy, bpm })
    a.bars.mid.fill(mid)
    b.bars.mid.fill(mid)
    if (reason === 'bass' || reason === 'length') a.bars.low.fill(0, 56, 62)
    const fits = plan(a, b, { ...OPTS, timing: { mode: 'auto' }, lengthSec: 10, cutSec: 16 })
    const first = fits[0]
    const note = { reason, outMs: first.outMs, inMs: first.inMs }
    const choose = (choices = fits) => preferForPair(choices, note, a, b, overlap)
    const result = choose()
    expect(fits).toContain(result)
    expect(fits[0]).toBe(first)
    return { first, result, choose }
  }

  it('неудачный вход меняет точку B', () => {
    const { first, result } = example('entry')
    expect(first.inMs).toBe(0)
    expect(result.inMs).toBe(1875)
  })
  it('голос выбирает меньшее пересечение', () => {
    const { first, result } = example('voice', 0.6, 128, 0.6)
    expect(result.parts.vocal).toBeGreaterThan(first.parts.vocal)
  })
  it('бас выбирает переход с меньшим одновременным низом', () => {
    const { first, result } = example('bass', 0.3, 126)
    expect(first.kind).toBe('smooth')
    expect(result.kind).toBe('bass')
    expect(result.outMs).toBe(105000)
    expect(overlap(result)).toBeGreaterThan(10_000)
  })
  it('скачок темпа выбирает стык без изменения скорости B', () => {
    const { first, result } = example('tempo', 0.9, 124)
    expect(first.sync).toBe(true)
    expect(result.sync).toBe(false)
  })
  it('длина уменьшает реальное наложение', () => {
    const { first, result } = example('length', 0.3, 126)
    expect(result.kind).toBe('echo')
    expect(overlap(result)).toBeLessThan(overlap(first))
  })
  it('не заменяет план при другой причине тайминга или большой потере баллов', () => {
    const { first, result, choose } = example('entry')
    expect(choose([first])).toBe(first)
    expect(choose([first, { ...result, score: first.score - 0.09 }])).toBe(first)
    expect(choose([first, { ...result, timingReason: 'requestedStart' }])).toBe(first)
  })
})

describe('Локальная надёжность и двойной темп', () => {
  const withPulse = (ref: string, bpm: number, mask: number) => {
    const a = track(ref, { bpm })
    a.version = 2
    a.bars.accents = a.bars.energy.map(() => mask)
    a.bars.pulse = a.bars.energy.map(() => 95)
    return a
  }
  it('проверяет направление и чётность акцентов для каждого кандидата', () => {
    for (const [bpmA, bpmB, maskA, maskB, expected] of pulseVectors.octaves) {
      const a = withPulse('a', Number(bpmA), Number(maskA))
      const b = withPulse('b', Number(bpmB), Number(maskB))
      const choices = plan(a,b,OPTS)
      expect(choices.length).toBeGreaterThan(0)
      expect(choices.some(p => p.sync), JSON.stringify([bpmA,bpmB,maskA,maskB])).toBe(expected)
      // TRIAL05. Отношение сеток не должно попадать в скорость воспроизведения.
      for (const p of choices) for (const at of [0, p.bars / 2, p.bars]) {
        const tempo = tempoAt(p, at)
        const rate = tempo == null ? OPTS.rateB : tempo * p.beatRatio / b.bpm
        expect(rate).toBeCloseTo(1, 5)
      }
      if (!expected) expect(choices.every(p => p.kind !== 'bass' && p.kind !== 'drop')).toBe(true)
    }
  })
  it('устойчивая середина не разрешает синхронизацию на плавающем конце или входе', () => {
    for (const side of ['a','b']) {
      const a = withPulse('a',128,15)
      const b = withPulse('b',128,15)
      expect(plan(a,b,OPTS).some(p => p.sync)).toBe(true)
      if (side === 'a') a.bars.pulse!.fill(10, 40)
      else b.bars.pulse!.fill(10, 0, 18)
      const choices = plan(a,b,OPTS)
      expect(choices.length).toBeGreaterThan(0)
      expect(choices.every(p => !p.sync)).toBe(true)
    }
  })
})

describe('Сдвиг тона в самом стыке', () => {
  const keyed = (ref: string, key: number) => {
    const a = track(ref, { key })
    a.bars.localKey = a.bars.energy.map(() => key)
    a.bars.localKeyConf = a.bars.energy.map(() => 68)
    return a
  }
  const bass = (a: BlendAnalysis, b: BlendAnalysis) => plan(a, b, { ...OPTS, type: 'bass', cutSec: 0 })[0]

  it('локальная тональность на выходе важнее глобальной, прежний сдвиг больше не нужен', () => {
    const a = keyed('a', 0), b = keyed('b', 1)
    expect(bass(a,b).shift).toBe(-1)
    a.bars.localKey!.fill(1, 52)
    expect(bass(a,b).shift).toBe(0)
    expect(bass(a,b).parts.key).toBeCloseTo(1)
  })

  it('не транспонирует при слабых данных, смене ключа на стыке и сомнительном входе', () => {
    const a = keyed('a', 0), b = keyed('b', 1)
    b.bars.localKeyConf!.fill(6)
    expect(bass(a,b).shift).toBe(0)
    b.bars.localKeyConf!.fill(70)
    b.bars.localKey!.fill(2, 0, 16)
    expect(bass(a,b).shift).toBe(0)
    b.bars.localKey!.fill(1)
    for (let i = 0; i < 64; i += 2) b.bars.localKey![i] = 3
    expect(bass(a,b).shift).toBe(0)
  })

  it('не переносит уверенность второй версии на пару со старой картой', () => {
    expect(bass(keyed('a',0), track('b', {key:1})).shift).toBe(0)
    expect(bass(track('a',{key:0}), track('b',{key:1})).shift).toBe(-1)
  })
})

describe('Защита концовки в «Авто»', () => {
  const opts: PlanOpts = { ...OPTS, timing:{mode:'auto'}, cutSec:8 }
  const outgoing = (a: BlendAnalysis, options: PlanOpts) => plan(a, track('b'), options)
  it('принимает кульминацию от анализатора после четырёх тихих тактов без метки припева', async () => {
    const { climaxEnd } = await import('./sections')
    const a = track('a')
    const bands = Array.from({length:64}, (_,i) => i < 56 ? .55 : i < 60 ? .12 : .95)
    const chroma = bands.map((_,i) => {
      const c = new Float32Array(12)
      c[i < 56 ? 0 : i < 60 ? 3 : 7] = 1
      return c
    })
    a.bars = {energy:bands,low:bands,mid:bands,onsets:bands}
    a.phrases = phrasesOf(a.bars, chroma)
    expect(a.phrases).toContainEqual({bar:60,kind:'drop'})
    expect(climaxEnd(bands,a.phrases,true)).toBe(62)
    expect(climaxEnd(bands,a.phrases,false)).toBe(0)
    const choices = outgoing(a,opts)
    expect(choices[0].endAMs).toBeGreaterThanOrEqual(62 * 4 * a.beatMs)
    for (const p of choices.filter(p=>p.endAMs < 62 * 4 * a.beatMs)) expect(p.parts.cut).toBeLessThanOrEqual(.15)
  })

  it('бережёт одиночную инструментальную кульминацию до конца двух сильных тактов', () => {
    const a = track('a')
    a.bars.energy.fill(.3)
    a.bars.energy.fill(.95, 62)
    a.phrases = [{bar:0,kind:'body'}, {bar:62,kind:'drop'}]
    const top = outgoing(a, opts)
    expect(top.some(p=>p.cutOutMs>0)).toBe(true)
    for (const p of top.filter(p=>p.cutOutMs>0)) expect(p.parts.cut).toBeLessThanOrEqual(.15)
    expect(top[0].cutOutMs).toBe(0)
    expect(top[0].parts.cut).toBeGreaterThan(.15)
    a.bars.energy[63] = .3
    expect(outgoing(a, opts).some(p=>p.cutOutMs>0 && p.parts.cut>.15)).toBe(true)
  })

  it('понижает оценку среза припева, паузы и последней строки', () => {
    const a = track('a')
    const baseline = outgoing(a, opts)
    expect(baseline.some(p => p.cutOutMs > 0)).toBe(true)
    const withVoice = { ...opts, vocalsA: {confidence: .95, spans:[{startMs:117000,endMs:119800,role:'main' as const}]} }
    const compare = (next: TransitionPlan[]) => {
      expect(next[0].cutOutMs).toBe(0)
      for (const p of baseline.filter(x => x.cutOutMs > 0)) {
        const match = next.find(x => idOf(x) === idOf(p))
        if (match) expect(match.parts.cut).toBeLessThan(p.parts.cut)
      }
    }
    compare(outgoing(a, withVoice))
    for (const role of ['chorus','break'] as const) {
      a.sections = [{bar:56,role,confidence:.9}]
      compare(outgoing(a,opts))
    }
    a.sections = [{bar:56,role:'unknown',confidence:0}]
    expect(outgoing(a, opts)).toEqual(baseline)
  })
  it('сохраняет приоритет «Начать за N с»', () => {
    const a = track('a')
    const requested: PlanOpts = { ...opts, timing: {mode:'startBefore',seconds:24} }
    const baseline = outgoing(a,requested)
    a.sections = [{bar:48,role:'chorus',confidence:.95}]
    expect(outgoing(a,requested)).toEqual(baseline)
  })
})

it('плотные 100 → 71 с фильтром на один такт не разрешают сдвиг по неслышимой части B', () => {
  const a = track('a', { bpm:100, energy:.9, key:0 })
  const b = track('b', { bpm:71, energy:.9, key:1 })
  for (const x of [a,b]) {
    x.bars.low = x.bars.onsets = x.bars.energy
    x.bars.localKey = x.bars.energy.map(() => x.key!)
    x.bars.localKeyConf = x.bars.energy.map(() => 70)
  }
  const settings: PlanOpts = { ...OPTS, lengthSec:10, cutSec:0, timing:{mode:'auto'} }
  const first = plan(a,b,settings)[0]
  expect(first.kind).toBe('filter')
  expect(first.bars - first.inAtBar).toBe(1)
  expect(first.shift).toBe(0)
})

describe('Длина стыка по доступной записи и по голосу', () => {
  const opts: PlanOpts = {...OPTS, timing:{mode:'auto'},cutSec:0, lengthSec:16}
  function fresh(ref: string, energy = .2) {
    const a = track(ref, { bpm:120, energy })
    a.version = 2
    a.bars.onsets.fill(energy)
    a.bars.low.fill(energy)
    a.bars.mid.fill(energy)
    return a
  }

  it('при свободном месте доступны 1, 2, 4, 8 и 16 тактов и фраза начинается вовремя', () => {
    const a = fresh('a'), b = fresh('b')
    const choices = plan(a,b,opts)
    expect(choices[0].bars).toBe(16)
    expect(choices[0].kind).toBe('smooth')
    expect(choices[0].outMs).toBe(48*2000)
    expect(choices[0].inMs).toBe(0)
    expect(choices.map(p=>p.bars)).toEqual(expect.arrayContaining([1,2,4,8,16]))
    expect(plan(a,b,opts)).toEqual(choices)
    for (const p of choices) {
      const curves = curvesFor(p,24000)
      for (const deck of [curves.a,curves.b]) for (const keys of Object.values(deck))
        for (const point of keys) expect(point.bar).toBeGreaterThanOrEqual(0)
    }
  })
  it('две плотные реплики сокращают наложение, ручное время имеет приоритет', () => {
    const a = fresh('a', .9), b = fresh('b', .9)
    const voices = (startMs: number, endMs: number) => ({confidence:.95,spans:[{startMs,endMs,role:'main' as const}]})
    const dense = { ...opts, lengthSec:10, vocalsA:voices(90_000,128_000), vocalsB:voices(0,25_000) }
    const best = plan(a,b,dense)[0]
    // У эха собственный хвост звучит и после ухода сухого A.
    expect(curvesFor(best, 24000).promoteBar - best.inAtBar).toBeLessThanOrEqual(2)
    const exact:PlanOpts = { ...dense, timing:{mode:'startBefore',seconds:16} }
    expect(plan(a,b,exact)).toEqual(plan({...a,version:1},{...b,version:1},exact))
    expect(plan(a,b,{...dense,type:'smooth'})[0].bars).toBe(shapeOf('smooth',lengthBars(10,120)).bars)
  })
  it('исключает варианты за краем B даже со сменой скорости', () => {
    const a = fresh('a'), b = fresh('b')
    b.durationMs = b.endMs = 3700
    const safe = plan(a,b,{...opts,rateB:1.25})
    expect(safe.length).toBeGreaterThan(0)
    for (const p of safe) {
      const end = curvesFor(p,24000).endBar
      const used = (end - p.inAtBar) * 2000 * (p.sync ? p.beatRatio : 1.25)
      expect(p.inMs + used).toBeLessThanOrEqual(b.durationMs - 300)
    }
    b.durationMs = b.endMs = 900
    expect(plan(a,b,opts)).toEqual([])
  })
  it('отличает укороченное интро и совместные начала фраз от одного попадания в такт', () => {
    for (const intro of [1,4,8]) {
      const a = fresh('a'), b = fresh('b')
      b.phrases = [{bar:0,kind:'intro'},{bar:intro,kind:'body'}]
      a.phrases = [{bar:0,kind:'body'},{bar:64-intro,kind:'outro'}]
      const choices = plan(a,b,{...opts,lengthSec:10})
      const matched = choices.find(p => p.inAtBar === 0 && p.bars === intro)
      expect(choices[0]).toMatchObject({bars:intro, outMs:(64-intro)*2000, inMs:0, sync:true})
      const offset = choices.find(p => p.kind === choices[0].kind && p.bars !== intro)
      expect(offset).toBeDefined()
      expect(choices[0].score).toBeGreaterThan(offset!.score)
      expect(matched).toBeDefined()
      expect(matched!.parts.phrases).toBeGreaterThanOrEqual(.95)
    }
  })
})

it('один поздний фильтр отображается раз, даже если подготовка начиналась раньше', () => {
  const a = track('a',{bpm:100,energy:.9,tailMs:500})
  const b = track('b',{bpm:71,energy:.9})
  for (const t of [a,b]) {
    t.version = 2
    t.bars.low = t.bars.mid = t.bars.onsets = t.bars.energy
  }
  const voice = (startMs: number, endMs: number) => ({confidence:.95,spans:[{startMs,endMs,role:'main' as const}]})
  const options: PlanOpts = {...OPTS,lengthSec:10,cutSec:0,timing:{mode:'auto'},
    vocalsA:voice(a.endMs-20_000,a.endMs), vocalsB:voice(0,24_000)}
  const choices = plan(a,b,options)
  const filters = choices.filter(p => p.kind === 'filter')
  expect(filters).toHaveLength(1)
  expect(filters[0].vocalPickup).toBe(true)
  expect(filters[0].score).toBeCloseTo(.7419, 5)
  expect(filters[0]).toMatchObject({bars:2, inAtBar:1, outMs:148800, endAMs:153600, inMs:0})
  expect(plan(a,b,{...options,type:'filter'})[0].bars).toBe(4)
})

it('конец достоверной строки A освобождает середину перед голосом B', () => {
  const a = track('sc:a', { energy: .15 }), b = track('ym:b', { energy: .15 })
  a.version = b.version = 2
  const opts: PlanOpts = { ...OPTS, timing: { mode:'auto' }, cutSec: 0,
    vocalsA:{ confidence:.9, spans:[{ startMs:a.endMs - 7200, endMs:a.endMs - 2500, role:'main' }] },
    vocalsB:{ confidence:.9, spans:[{ startMs:29000, endMs:32000, role:'main' }] } }
  const variant = plan(a,b,opts).find(x => x.phraseEndBar !== undefined)!
  expect(variant?.kind).toBe('smooth')
  const end = variant.phraseEndBar!, curves = curvesFor(variant, 22050)
  const line = paramsAt(curves,end)
  expect([line.a.mid,line.b.mid]).toEqual([0,-18])
  expect(line.b.high).toBeGreaterThan(line.b.mid)
  expect(paramsAt(curves,end+.25).b.mid).toBe(0)
  expect(plan(a,b,{...opts, vocalsA:{ ...opts.vocalsA!, confidence:.3 }}).some(x => x.phraseEndBar)).toBe(false)
  expect(plan(a,b,{...opts, vocalsB:{ confidence:1, spans:[{startMs:300,endMs:2000,role:'main'}] }}).some(x => x.phraseEndBar)).toBe(false)
})

it('записанная пауза перед ударом остаётся без эха, активный такт не заглушаем', () => {
  const a = track('sc:a', {energy:.8}), b = track('ym:b', {energy:.85})
  a.version = b.version = 2
  b.phrases = [{bar:0,kind:'drop'}]
  const opts: PlanOpts = {...OPTS, timing:{mode:'auto'},cutSec:0}
  expect(plan(a,b,opts).some(x => x.naturalBreak)).toBe(false)
  a.bars.energy[63] = .02
  const variant = plan(a,b,opts).find(x => x.naturalBreak)!
  expect(variant?.kind).toBe('drop')
  const curves = curvesFor(variant,24000)
  expect(curves.a.feedback).toBeUndefined()
  expect(curves.a.echoSend).toBeUndefined()
  expect(paramsAt(curves,variant.bars-.5).a.gain).toBe(1)
  expect(paramsAt(curves,curves.endBar).b.gain).toBe(1)
})

it('длинный стык без синка снижает избыток локальной громкости относительно equal-power', async () => {
  const { loudnessOf } = await import('./loudness')
  const { balanceAmbient } = await import('./planner')
  const local: number[] = []
  const signal = Float32Array.from({length:11025*16}, (_, i) =>
    (.01 + .009 * Math.sin(Math.PI*i/(11025*16))) * Math.sin(2*Math.PI*440*i/11025))
  loudnessOf(signal,local)
  expect(local).toHaveLength(16)
  const a = track('sc:a', {gridStable:false,bpm:120}), b = track('ym:b', {gridStable:false,bpm:120})
  a.version = b.version = 2
  a.localLufs = [...Array(104).fill(-45), ...local, ...Array(8).fill(-45)]
  b.localLufs = [...local,...Array(112).fill(-45)]
  const rows = plan(a,b,{...OPTS,timing:{mode:'auto'},cutSec:0})
  expect(rows.some(x=>x.ambientTrim && !x.sync)).toBe(true)
  const raw: TransitionPlan = {...rows[0],kind:'smooth',sync:false,bars:8,outMs:104000,endAMs:120000,inAtBar:0,inMs:0}
  delete raw.ambientTrim
  const aligned = balanceAmbient(raw,a,b)
  const mix = curvesFor(aligned,22050)
  let base = 0, actual = 0
  for (let i=1;i<16;i++) {
    const {a:left,b:right} = paramsAt(mix,i/2)
    const target = local[0] + (local[15]-local[0])*i/16
    base += Math.abs(local[i]-target)
    actual += Math.abs(local[i]+10*Math.log10(left.gain**2+right.gain**2)-target)
  }
  expect(actual).toBeLessThan(.2*base)
  expect(paramsAt(mix,0).a.gain).toBe(1)
  expect(paramsAt(mix,8).b.gain).toBe(1)
  delete b.localLufs
  expect(balanceAmbient(raw,a,b)).toBe(raw)
})

it('верхние атаки уступают основной строке другой деки, без меток и после окончания всё как прежде', async () => {
  const { protectVoice } = await import('./planner')
  const a = track('sc:a', {bpm:120}), b = track('ym:b', {bpm:120})
  b.bars.highAttack = b.bars.energy.map(() => .75)
  b.bars.energy.fill(.75)
  b.bars.onsets.fill(.75)
  const options = {...OPTS, vocalsA:{confidence:.9, spans:[{startMs:113000,endMs:116000,role:'main' as const}]}}
  const raw: TransitionPlan = {...plan(a,b,OPTS)[0],kind:'smooth',sync:false,bars:8,outMs:104000,endAMs:120000,inAtBar:0,inMs:0}
  const guarded = protectVoice(raw,a,b,options)
  expect(guarded.highTrimB?.[20]).toBe(-4.5)
  expect(guarded.highTrimA).toBeUndefined()
  for (const hz of [22050,24000]) {
    const original = curvesFor(raw,hz), next = curvesFor(guarded,hz)
    const v = paramsAt(original,5), actual = paramsAt(next,5)
    expect(actual.b.high).toBeCloseTo(v.b.high - 4.5)
    expect(actual.a).toEqual(v.a)
    expect(actual.b.mid).toBe(v.b.mid)
    expect(paramsAt(next,8)).toEqual(paramsAt(original,8))
  }
  expect(protectVoice(raw,a,b,{...options,vocalsA:{...options.vocalsA,confidence:.5}})).toBe(raw)
  delete b.bars.highAttack
  expect(protectVoice(raw,a,b,options)).toBe(raw)
})
