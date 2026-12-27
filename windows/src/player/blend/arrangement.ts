import { guidedSwap } from './groove'
// Зеркала BlendPlanner+Score.swift и BlendPlannerScore.kt. Все времена в миллисекундах записи.
// v1 знает только целые такты. Внутри такта точку удара не угадываем.
import type { BlendAnalysis } from './analysis'
import { deckValue } from './automation'
import { curvesFor, tempoAt, type BlendCurves } from './curves'
import type { TransitionPlan } from './planner'
import type { VocalTiming } from './tail'

export function reliableSpans(cues: VocalTiming | undefined, duration: number) {
  if (!cues || !(cues.confidence >= 0.75 && cues.confidence <= 1)) return []
  return cues.spans.filter(s => s.startMs >= 0 && s.startMs < s.endMs && s.endMs <= duration)
    .sort((x, y) => x.startMs - y.startMs)
}

type Spans = ReturnType<typeof reliableSpans>

// Относительные полосы v2 не отличают голос от солирующего инструмента.
// Два соседних такта с выраженной серединой дают только слабую подсказку для оценки.
export function acousticSpans(t: BlendAnalysis): Spans {
  const spans: Spans = []
  if (t.version < 2 || !(t.beatMs > 0)) return spans
  const { mid, low, energy, onsets } = t.bars
  let first = 0
  for (let i = 0; i <= mid.length; i++) {
    if (i < mid.length && mid[i] >= 0.62 && energy[i] >= 0.25 &&
        mid[i] >= low[i] + 0.12 && onsets[i] <= 0.82) continue
    if (i - first >= 2) {
      const startMs = Math.max(0, t.startMs, t.firstBeatMs + (t.downbeat + 4 * first) * t.beatMs)
      const endMs = Math.min(t.durationMs, t.endMs, t.firstBeatMs + (t.downbeat + 4 * i) * t.beatMs)
      if (endMs > startMs) spans.push({ startMs, endMs, role: 'main' })
    }
    first = i + 1
  }
  return spans
}

// Вокальные строки могут лежать друг на друге. Префикс максимальных окончаний
// монотонен даже для длинной реплики с короткими бэками внутри неё.
export function spanIndex(spans: Spans) {
  const ends = new Float64Array(spans.length)
  for (let i = 0; i < spans.length; i++) ends[i] = Math.max(ends[i-1] ?? 0, spans[i].endMs)
  return (ms: number) => {
    let lo = 0, hi = ends.length
    while (lo < hi) {
      const mid = (lo + hi) >> 1
      if (ends[mid] <= ms) lo = mid + 1
      else hi = mid
    }
    return lo
  }
}

/** Кэш ограничен одной парой. Темп, громкость и частота дискретизации здесь постоянны. */
export function voiceContext(a: Spans, b: Spans) {
  return { a, b, startA:spanIndex(a), startB:spanIndex(b), curves: new Map<string, BlendCurves>() }
}

/** Длительность слышимого пересечения с весом обеих огибающих, в секундах.
 *  Такты B отсчитываем от cue. В синке обе сетки идут по общему темпу. */
export function vocalOverlap(plan: TransitionPlan, ctx: ReturnType<typeof voiceContext>,
  barA: number, barB: number, held = false): number {
  const { a, b } = ctx
  const join = plan.inAtBar
  const until = plan.kind === 'echo' ? join + 0.5 : plan.bars
  if (!a.length || !b.length || join >= until) return 0
  const ratio = plan.sync ? plan.beatRatio : plan.tempoB / plan.tempoA
  const startB = (bar: number) => plan.inMs + (bar - join) * ratio * barB
  const ai = ctx.startA(plan.outMs + join * barA)
  const bi = ctx.startB(plan.inMs)
  if (ai >= a.length || bi >= b.length || a[ai].startMs >= plan.outMs + until * barA ||
      b[bi].startMs >= startB(until)) return 0
  const id = `${plan.kind}:${plan.bars}:${join}:${plan.bassSwapBar ?? ''}:${plan.vocalPickup ? 1 : 0}:${plan.phraseEndBar ?? ''}`
  let curves = ctx.curves.get(id)
  if (!curves) {
    curves = curvesFor(plan,24000)
    ctx.curves.set(id, curves)
  }
  const gain = 10 ** (plan.gainDb / 20)
  let seconds = 0
  // Небольшие окна с точным пересечением границ реплик, включая короткие слова.
  let first = bi
  for (let i = ai; i < a.length; i++) {
    const left = a[i]
    const start = Math.max(join, (left.startMs - plan.outMs) / barA)
    if (start >= until) break
    const end = Math.min(until, (left.endMs - plan.outMs) / barA)
    if (start >= end) continue
    const fromB = startB(start), toB = startB(end)
    while (first < b.length && b[first].endMs <= fromB) first++
    for (let j = first; j < b.length; j++) {
      const right = b[j]
      if (right.startMs >= toB) break
      if (right.endMs <= fromB) continue
      const lo = Math.max(start, join + (right.startMs - plan.inMs) / (ratio * barB))
      const hi = Math.min(end, join + (right.endMs - plan.inMs) / (ratio * barB))
      const weight = (left.role === 'main' ? 1 : 0.25) * (right.role === 'main' ? 1 : 0.25)
      for (let from = lo; from < hi; from += 0.125) {
        const width = Math.min(0.125, hi - from)
        const at = from + width / 2
        const level = deckValue(curves, 'a', 'gain', at, gain) * deckValue(curves, 'b', 'gain', at, gain)
        const tempo = held ? plan.tempoA : (tempoAt(plan, at) ?? plan.tempoA)
        seconds += width * 240 / tempo * level * weight
      }
    }
  }
  return seconds
}

const strong = (a: BlendAnalysis, index: number) =>
  a.bars.low[index] >= 0.6 && a.bars.onsets[index] >= 0.6 && a.bars.energy[index] >= 0.6

export function denseAt(a: BlendAnalysis, index: number) {
  return a.gridStable && strong(a, index) && strong(a, index + 1)
}

/** Не сдвигаем штатный обмен ради одиночного всплеска. Нужны два устойчивых такта B.
 *  При непрерывном басе B ищем спад A рядом с серединой. */
export function bassTransfer(a: BlendAnalysis, b: BlendAnalysis, out: number, entry: number, n: number, ratio: number) {
  if (!a.gridStable || !b.gridStable || !(ratio > 0)) return
  // Полная карта без низа B. Оставляем A до последних 1/4 такта для плавного выхода.
  const end = entry + Math.ceil(n * ratio)
  if (entry >= 0 && n > 0 && end <= b.bars.low.length && a.bars.low[out + Math.floor(n / 2)] >= .4 &&
      b.bars.low.slice(entry, end).every((v, i) => v < .15 && !b.bars.kicks?.[entry + i])) return n - .25
  if (a.bars.kicks && b.bars.kicks) return guidedSwap(a.bars, b.bars, out, entry, n, ratio)
  const middle = n / 2
  const first = b.bars.low.findIndex((low, j) => j >= entry && low >= 0.4 && b.bars.onsets[j] >= 0.35 &&
    b.bars.low[j + 1] >= 0.4 && b.bars.onsets[j + 1] >= 0.35)
  if (first < 0) return
  const attack = (first - entry) / ratio
  if (attack > middle && a.bars.low[out + Math.floor(middle)] >= 0.4) return Math.min(n - 0.25, attack)
  for (let i = Math.max(1, Math.ceil(middle - 1), Math.ceil(attack)); i <= Math.min(n - 1, middle + 1); i++) {
    const j = entry + Math.floor(i * ratio)
    if (a.bars.low[out + i - 1] - a.bars.low[out + i] > 0.3 && b.bars.low[j] >= 0.4) return i
  }
}
