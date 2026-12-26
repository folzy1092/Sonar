// Время на обеих полосах — одни и те же секунды пробы. Никаких догадок о форме сигнала.
import { deckValue } from './automation'
import { curvesFor, keyBars } from './curves'
import { previewClock, RATE, type PreviewChoice } from './preview'
import { reliableSpans } from './arrangement'
import type { VocalTiming } from './tail'

export interface LaneSource {
  durationMs: number
  stable: boolean
  timing?: VocalTiming
}

export type LaneChoice = PreviewChoice & { sourceA: LaneSource; sourceB: LaneSource }

export function lanes(choice: LaneChoice) {
  const { plan } = choice
  if (![plan.bars, plan.tempoA, plan.tempoB, choice.bpmA, choice.bpmB, plan.beatRatio].every(n => n > 0 && Number.isFinite(n)) ||
      plan.bars > 64 || !(plan.inAtBar >= 0 && plan.inAtBar <= plan.bars)) return null
  const curves = curvesFor(plan, RATE / 2)
  const swap = plan.kind === 'bass' ? plan.bassSwapBar ?? plan.bars / 2 : undefined
  if (swap !== undefined && !(swap > 0 && swap < plan.bars)) return null
  const keys = keyBars(curves, 0, curves.endBar)
  if (swap !== undefined) keys.push(swap)
  const points = previewClock(choice, curves.endBar, keys)
  const start = points[0].time
  const seconds = points[points.length - 1].time - start
  const x = (i: number) => (points[i].time - start) / seconds
  const trim = 10 ** (plan.gainDb / 20)
  function lane(side: 'a' | 'b', data: LaneSource, offset: number) {
    const from = side === 'a' ? 0 : points.findIndex(p => p.bar === plan.inAtBar)
    const ms = [offset]
    const gain: [number, number][] = []
    for (let i = from; i < points.length; i++) {
      const p = points[i]
      if (i > from) {
        const prev = points[i - 1]
        ms.push(ms[ms.length - 1] + 500 * (prev[side] + p[side]) * (p.time - prev.time))
      }
      gain.push([x(i), deckValue(curves, side, 'gain', p.bar, trim)])
    }
    // Между соседними узлами OfflineAudioContext линейно меняет скорость источника.
    function at(t: number) {
      if (t <= offset) return x(from)
      if (t >= ms[ms.length - 1]) return 1
      let a = 0, b = ms.length - 1
      while (b - a > 1) {
        const mid = (a + b) >> 1
        if (ms[mid] <= t) a = mid
        else b = mid
      }
      const v = points[from+a][side], w = points[from+b][side]
      const u = (t - ms[a]) / (ms[b] - ms[a])
      const fraction = u * (v+w) / (v + Math.sqrt(v*v + u*(w*w-v*v)))
      return x(from+a) + fraction * (x(from+b) - x(from+a))
    }
    const all = reliableSpans(data.timing, data.durationMs)
    const spans: { left: number; right: number; role: 'main' | 'adlib' }[] = []
    for (const span of all) {
      const left = at(span.startMs), right = at(span.endMs)
      if (right > left) spans.push({ left, right, role: span.role })
    }
    return { gain, spans, timed: all.length > 0, offset, end: Math.min(data.durationMs, ms[ms.length - 1]) }
  }
  return {
    seconds,
    a: lane('a', choice.sourceA, plan.outMs),
    b: lane('b', choice.sourceB, plan.inMs),
    bars: choice.sourceA.stable ? points.flatMap((p,i) => Number.isInteger(p.bar) ? [x(i)] : []) : [],
    swap: swap === undefined ? undefined : x(points.findIndex(p => p.bar === swap)),
  }
}

export type Marker = 'start' | 'end' | 'swap'

/** Только прослушивание. Значения относительно первой точки исходного плана, в долях A. */
export function editor(choice: LaneChoice) {
  const { plan, sourceA, sourceB } = choice
  if (!sourceA.stable || !sourceB.stable || !['bass','filter','smooth'].includes(plan.kind) ||
      plan.inAtBar !== 0 || plan.bars < 2 || plan.bars > 32 || !(choice.bpmA > 0 && choice.bpmB > 0)) return null
  const beat = 60000 / choice.bpmA
  const first = plan.outMs, n = plan.bars * 4
  const startMin = Math.max(-8, Math.ceil((12000 * plan.tempoA / choice.bpmA - first) / beat))
  const endMax = Math.min(n + 8, Math.floor((sourceA.durationMs - first) / beat))
  if (startMin > 0 || endMax < n) return null
  const original = { start: 0, end: n, swap: (plan.bassSwapBar ?? plan.bars / 2) * 4 }
  function bounds(d: typeof original) {
    const bass = plan.kind === 'bass'
    return {
      start: [startMin, Math.min(8, d.end-4, bass ? d.swap-1 : Infinity)],
      end: [Math.max(n-8, d.start+4, bass ? d.swap+1 : 0), endMax],
      swap: [d.start+1, d.end-1],
    }
  }
  function edit(d: typeof original): LaneChoice | null {
    const limits = bounds(d)
    for (const k of (plan.kind === 'bass' ? ['start','end','swap'] : ['start','end']) as Marker[]) {
      if (!(limits[k][0] <= d[k] && d[k] <= limits[k][1])) return null
    }
    const outMs = first + beat * d.start, endAMs = first + beat * d.end
    const next: LaneChoice = { ...choice, plan: { ...plan, outMs, endAMs, bars: (d.end-d.start)/4,
      cutOutMs: Math.max(0, plan.endAMs + plan.cutOutMs - endAMs),
      bassSwapBar: plan.kind === 'bass' ? (d.swap-d.start)/4 : undefined } }
    const shape = lanes(next)
    if (!shape || shape.seconds > 123) return null
    const endB = plan.inMs + (plan.sync ? next.plan.bars * 240000 * plan.beatRatio / choice.bpmB :
      shape.seconds * 1000 * plan.tempoB / choice.bpmB)
    return endB + 15000 * plan.tempoB / choice.bpmB <= sourceB.durationMs ? next : null
  }
  return { original, bounds, edit, ms: (v: number) => first + beat * v }
}
