import type { BlendAnalysis } from './analysis'
import { makeFixedTempoTarget, type FixedTempoTarget } from './fixed-tempo'

export const MAX_CHECK = 12
export const TEMPO_PREFETCH = 3

interface Item { ref: string }
interface PickInput<T extends Item> {
  target?: FixedTempoTarget
  seed: BlendAnalysis
  current?: BlendAnalysis
  items: readonly T[]
  seen: Set<string>
  canUse: (item: T) => boolean
  cached?: (ref: string) => boolean
  analysis: (ref: string, stop: AbortSignal) => Promise<BlendAnalysis | null>
  currentRun: () => boolean
}

export function rhythmProfile(a: BlendAnalysis) {
  const b = a.bars
  const n = b.low.length
  if (![b.energy, b.onsets, b.mid].every(v => v.length === n)) return
  const valid = Array.from({ length: n }, (_, i) => i)
    .filter((i) => [b.energy[i], b.low[i], b.onsets[i], b.mid[i]].every(x => x >= 0 && x <= 1))
  const indices = valid
    .sort((i, j) => (b.low[j] + b.onsets[j]) - (b.low[i] + b.onsets[i]))
    .slice(0, Math.ceil(valid.length / 2))
  const mean = (v: readonly number[]) => indices.reduce((sum, i) => sum + v[i], 0) / Math.max(1, indices.length)
  if (!indices.length) return
  return [mean(b.low), mean(b.onsets), mean(b.mid), mean(b.energy)]
}

function difference(a: readonly number[], b: readonly number[]) {
  return a.reduce((score, value, i) => score + Math.abs(value - b[i]), 0) / a.length
}

/** Характер исходника удерживает подбор, соседний трек сглаживает переход. */
export async function pickFixedTempoTracks<T extends Item>(input: PickInput<T>): Promise<T[]> {
  if (input.target && input.target.seedRef !== input.seed.ref) return []
  const unique = new Set<string>()
  const pool = input.items.filter((item) => {
    if (item.ref === input.seed.ref || input.seen.has(item.ref) || unique.has(item.ref) || !input.canUse(item)) return false
    unique.add(item.ref)
    return true
  }).slice(0, MAX_CHECK)
  const seed = rhythmProfile(input.seed)
  if (!seed) return []
  const current = (input.current && rhythmProfile(input.current)) ?? seed
  const anchor = makeFixedTempoTarget(input.seed, 1)?.bpm
  const previous = (input.current && makeFixedTempoTarget(input.current, 1)?.bpm) ?? anchor
  const out: { item: T; rank: number; bpm?: number }[] = []
  // Сначала проверяем кеш. Не задерживаем готовый старт из-за холодного запроса.
  const cached = input.cached
  if (cached) pool.sort((a, b) => Number(cached(b.ref)) - Number(cached(a.ref)))
  for (let i = 0; i < pool.length && !out.length;) {
    if (!input.currentRun()) return []
    const batch = pool.slice(i, i + TEMPO_PREFETCH)
    if (cached && cached(batch[0].ref)) {
      const cold = batch.findIndex(item => !cached(item.ref))
      if (cold > 0) batch.splice(cold)
    }
    // После первой подходящей песни даём соседним анализам короткий срок.
    // Прерывается только наше ожидание, общий анализ плеера остаётся в очереди.
    const stop = new AbortController()
    const interrupted = new Promise<null>(resolve => stop.signal.addEventListener('abort', () => resolve(null), { once: true }))
    let timer: ReturnType<typeof setTimeout> | undefined
    const group = await Promise.all(batch.map(async (item, j) => {
      input.seen.add(item.ref)
      const probe = await Promise.race([input.analysis(item.ref, stop.signal), interrupted]).catch(() => null)
      if (stop.signal.aborted) {
        input.seen.delete(item.ref)
        return
      }
      if (!probe || probe.ref !== item.ref) return
      const profile = rhythmProfile(probe)
      if (!profile) return
      const character = difference(seed, profile)
      const bpm = makeFixedTempoTarget(probe, 1)?.bpm
      // Без надёжного BPM требуем более близкого звучания. Октавы не склеиваем.
      if (character > (bpm && anchor ? 0.24 : 0.12)) return
      const drift = bpm && anchor ? Math.abs(Math.log(bpm / anchor)) : 0.1
      const jump = bpm && previous ? Math.abs(Math.log(bpm / previous)) : 0.1
      if (drift > 0.25 || jump > 0.22) return
      const rank = character + 0.25 * difference(current, profile) + 0.3 * drift + 0.4 * jump + 0.002 * (i + j)
      if (timer === undefined) timer = setTimeout(() => stop.abort(), 350)
      return { item, rank, bpm }
    })).finally(() => clearTimeout(timer))
    i += batch.length
    if (!input.currentRun()) return []
    for (const match of group) if (match && input.canUse(match.item)) out.push(match)
  }
  const [first, ...rest] = out.sort((a, b) => a.rank - b.rank)
  if (!first) return []
  const next = rest.find(({ bpm }) => !bpm || !first.bpm || Math.abs(Math.log(bpm / first.bpm)) <= 0.22)
  return next ? [first.item, next.item] : [first.item]
}
