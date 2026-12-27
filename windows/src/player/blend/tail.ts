import type { BlendAnalysis } from './analysis'
import { BEATS_PER_BAR } from './structure'

export interface VocalTiming {
  /** Доверие к покрытию синхронного текста, не к одной последней строке. */
  confidence: number
  spans: readonly { startMs: number; endMs: number; role: 'main' | 'adlib' }[]
}

export interface TailEstimate {
  atMs: number
  confidence: number
}

export interface BlendTail {
  audibleEndMs: number
  vocalEnd?: TailEstimate
  coda?: { startMs: number; endMs: number; confidence: number }
  fadeStart?: TailEstimate
  lastBeat?: TailEstimate
}

const WINDOW = 6
const STEADY = 0.65
const MIN_RHYTHM = 0.12
const FIT_VOCAL = 0.75
const FADE_FLOOR = 0.46
const REBOUND = 0.12

function avg(xs: readonly number[], from: number, until: number) {
  let sum = 0
  for (let i = from; i < until; i++) sum += xs[i]
  return sum / (until - from)
}

function median(xs: readonly number[]) {
  const values = [...xs].sort((a, b) => a - b)
  const i = Math.floor(values.length / 2)
  return values.length % 2 ? values[i] : (values[i - 1] + values[i]) / 2
}

function completeBars(a: BlendAnalysis) {
  return Math.min(a.bars.energy.length, a.bars.low.length, a.bars.mid.length, a.bars.onsets.length)
}

const position = (a: BlendAnalysis, bar: number) => a.firstBeatMs + (a.downbeat + BEATS_PER_BAR * bar) * a.beatMs
const barLength = (a: BlendAnalysis) => BEATS_PER_BAR * a.beatMs

function rhythmOf(a: BlendAnalysis, n: number) {
  return Array.from({ length: n }, (_, i) => Math.min(a.bars.low[i], a.bars.onsets[i]))
}

function latestBeat(rhythm: readonly number[], ref: number) {
  for (let i = rhythm.length - 1; i > 0; i--) {
    if (rhythm[i] >= ref * STEADY && rhythm[i - 1] >= ref * STEADY) return i
  }
  return -1
}

function fadeOf(a: BlendAnalysis, rhythm: readonly number[], vocalEnd: TailEstimate | undefined) {
  const n = rhythm.length
  // Only a decline that lasts to the end counts; a breakdown before a new drop does not.
  for (let i = Math.max(WINDOW, n - 24); i <= n - 4; i++) {
    if (vocalEnd && position(a, i + 1) < vocalEnd.atMs) continue
    if (a.phrases.some((p) => p.kind === 'drop' && p.bar > i && p.bar < n)) continue
    const base = avg(rhythm, i - WINDOW, i)
    if (base < MIN_RHYTHM) continue
    const first = avg(rhythm, i, i + 2) / base
    const last = avg(rhythm, n - 2, n) / base
    if (first < 0.55 || first > 0.88 || last > FADE_FLOOR || first - last < 0.32) continue
    let low = first
    let rebound = false
    for (let j = i + 1; j + 1 < n; j++) {
      const pair = avg(rhythm, j, j + 2) / base
      if (pair > low + REBOUND || rhythm[j] > base * 1.08) { rebound = true; break }
      low = Math.min(low, pair)
    }
    if (!rebound) return { atMs: position(a, i), confidence: 0.8 }
  }
  return undefined
}

function vocalEndOf(a: BlendAnalysis, timing: VocalTiming | undefined) {
  if (!timing || !Number.isFinite(timing.confidence) || timing.confidence < FIT_VOCAL || timing.confidence > 1) return
  const main = timing.spans.filter((s) => s.role === 'main')
  if (!main.length || timing.spans.some((s) => !(s.startMs >= 0 && s.startMs < s.endMs && s.endMs <= a.endMs))) return
  return { atMs: main.reduce((m, s) => Math.max(m, s.endMs), 0), confidence: timing.confidence }
}

/** Times are in recording ms. A quiet mid band is not evidence that the vocals ended. */
export function analyzeBlendTail(a: BlendAnalysis, vocals?: VocalTiming): BlendTail {
  const n = completeBars(a)
  const vocalEnd = vocalEndOf(a, vocals)
  const result: BlendTail = { audibleEndMs: a.endMs, ...(vocalEnd && { vocalEnd }) }
  if (!a.gridStable || !(a.bpmConf >= 0.55) || !(barLength(a) > 0) || n < WINDOW + 4) return result
  const rhythm = rhythmOf(a, n)
  if (rhythm.some((v) => !Number.isFinite(v))) return result
  const ref = median(rhythm)
  if (ref < MIN_RHYTHM) return result
  const last = latestBeat(rhythm, ref)
  if (last >= 0) result.lastBeat = { atMs: position(a, last), confidence: 0.75 }
  const fade = fadeOf(a, rhythm, vocalEnd)
  if (fade && result.lastBeat && fade.atMs <= result.lastBeat.atMs) result.fadeStart = fade
  if (!vocalEnd) return result

  const start = Math.max(0, Math.ceil((vocalEnd.atMs - position(a, 0)) / barLength(a)))
  const end = result.fadeStart ? Math.round((result.fadeStart.atMs - position(a, 0)) / barLength(a)) : n
  if (end - start < 4 || a.phrases.some((p) => p.kind === 'drop' && p.bar >= start && p.bar < n)) return result
  // Require steady rhythm through the proposed window, not a few loud bars before a pause or another section.
  const baselineEnergy = median(a.bars.energy.slice(0, n))
  if (!(baselineEnergy >= MIN_RHYTHM)) return result
  for (let i = start; i < end; i++) {
    if (!(rhythm[i] >= ref * STEADY && a.bars.energy[i] >= baselineEnergy * 0.55)) return result
  }
  result.coda = { startMs: position(a, start), endMs: position(a, end), confidence: Math.min(0.85, vocalEnd.confidence) }
  return result
}

/** First sustained rhythmic entry for each possible cue bar, computed only once per pair. */
export function rhythmicEntries(a: BlendAnalysis): (number | undefined)[] {
  const n = completeBars(a)
  if (!a.gridStable || n < 2) return []
  const rhythm = rhythmOf(a, n)
  if (rhythm.some((v) => !Number.isFinite(v))) return []
  const ref = median(rhythm)
  if (ref < MIN_RHYTHM) return []
  const result = Array<number | undefined>(n)
  let next: number | undefined
  for (let i = n - 2; i >= 0; i--) {
    if (rhythm[i] >= ref * STEADY && rhythm[i + 1] >= ref * STEADY) next = i
    result[i] = next
  }
  return result
}

/** Согласовано для воспроизведения и сохранённого прогноза. Скорость второй записи может быть до 2×. */
export function fallbackOverlapMs(requested: number, duration: number, rate: number,
  incoming: number, analysis?: BlendAnalysis | null) {
  if (duration < 20_000 || !(rate > 0)) return 0
  const material = analysis && analysis.endMs > analysis.startMs ? analysis.endMs - analysis.startMs : Infinity
  const span = Math.min(requested, duration / (3 * rate), Math.min(incoming > 0 ? incoming : Infinity, material) / 6)
  return span >= 100 ? span : 0
}

/** Внутренняя пауза подтверждена возвратом музыки. Тишина на краю файла сама по себе не пауза. */
export function protectedPauseEnd(a: BlendAnalysis): number | undefined {
  if (!a.gridStable || !a.sections) return
  for (let i = a.sections.length - 2; i >= 0; --i) {
    const section = a.sections[i]
    const next = a.sections[i + 1].bar
    if (section.role !== 'break' || !(section.confidence >= 0.7) || next <= section.bar) continue
    const end = position(a, next)
    if (end > a.startMs && end < a.endMs) return end
  }
}

/** Запас до физического EOF проверяется в планировщике отдельно. Заполнять переход
 * конечной тишиной B нельзя, даже если длина файла позволяет. Время — в мс записи. */
export function fitsBlendMaterial(a: BlendAnalysis, b: BlendAnalysis, outMs: number, endAMs: number,
  inMs: number, usedB: number, auto: boolean): boolean {
  if (!(outMs >= 0 && outMs < a.endMs && endAMs > outMs && inMs >= 0 && usedB > 0 &&
    inMs + usedB <= b.endMs + 0.1 && inMs + usedB > b.startMs)) return false
  if (!auto) return true
  const pause = protectedPauseEnd(a)
  return pause === undefined || outMs >= pause
}
