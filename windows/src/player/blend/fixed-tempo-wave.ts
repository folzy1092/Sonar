import type { BlendAnalysis } from './analysis'
import { makeFixedTempoTarget, type FixedTempoTarget } from './fixed-tempo'

const MAX_CHECK = 12
export const TEMPO_PREFETCH = 3

interface Item { ref: string }
interface PickInput<T extends Item> {
  target?: FixedTempoTarget
  seed: BlendAnalysis
  current?: BlendAnalysis
  items: readonly T[]
  seen: Set<string>
  canUse: (item: T) => boolean
  analysis: (ref: string) => Promise<BlendAnalysis | null>
  currentRun: () => boolean
}

export function rhythmProfile(a: BlendAnalysis) {
  const b = a.bars
  const n = Math.min(b.energy.length, b.low.length, b.onsets.length, b.mid.length)
  const indices = Array.from({ length: n }, (_, i) => i)
    .filter((i) => [b.energy[i], b.low[i], b.onsets[i], b.mid[i]].every(Number.isFinite))
    .sort((i, j) => (b.low[j] + b.onsets[j]) - (b.low[i] + b.onsets[i]))
    .slice(0, Math.ceil(n / 2))
  const mean = (v: readonly number[]) => indices.reduce((sum, i) => sum + v[i], 0) / Math.max(1, indices.length)
  if (!indices.length) return
  return [mean(b.low), mean(b.onsets), mean(b.mid), mean(b.energy)]
}

function difference(a: readonly number[], b: readonly number[]) {
  return a.reduce((score, value, i) => score + Math.abs(value - b[i]), 0) / a.length
}

/** Характер исходника удерживает подбор, соседний трек сглаживает переход. */
export async function pickFixedTempoTracks<T extends Item>(input: PickInput<T>): Promise<T[]> {
  const unique = new Set<string>()
  const pool = input.items.filter((item) => {
    if (input.seen.has(item.ref) || unique.has(item.ref) || !input.canUse(item)) return false
    unique.add(item.ref)
    return true
  }).slice(0, MAX_CHECK)
  const seed = rhythmProfile(input.seed)
  if (!seed) return []
  const current = (input.current && rhythmProfile(input.current)) ?? seed
  const anchor = input.target?.bpm
  const previous = (input.current && makeFixedTempoTarget(input.current, 1)?.bpm) ?? anchor
  const out: { item: T; rank: number; bpm?: number }[] = []
  for (let i = 0; i < pool.length && !out.length; i += TEMPO_PREFETCH) {
    if (!input.currentRun()) return []
    const group = await Promise.all(pool.slice(i, i + TEMPO_PREFETCH).map(async (item, j) => {
      input.seen.add(item.ref)
      const probe = await input.analysis(item.ref).catch(() => null)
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
      return { item, rank, bpm }
    }))
    if (!input.currentRun()) return []
    for (const match of group) if (match) out.push(match)
  }
  const [first, ...rest] = out.sort((a, b) => a.rank - b.rank)
  if (!first) return []
  const next = rest.find(({ bpm }) => !bpm || !first.bpm || Math.abs(Math.log(bpm / first.bpm)) <= 0.22)
  return next ? [first.item, next.item] : [first.item]
}
