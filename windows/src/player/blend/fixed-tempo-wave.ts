import type { BlendAnalysis } from './analysis'
import { fixedTempoRate, type FixedTempoTarget } from './fixed-tempo'

const MAX_CHECK = 12
export const TEMPO_PREFETCH = 3

interface Item { ref: string }
interface PickInput<T extends Item> {
  target: FixedTempoTarget
  seed: BlendAnalysis
  current?: BlendAnalysis
  items: readonly T[]
  seen: Set<string>
  canUse: (item: T) => boolean
  analysis: (ref: string) => Promise<BlendAnalysis | null>
  currentRun: () => boolean
}

function rhythmProfile(a: BlendAnalysis): [number, number, number] {
  const b = a.bars
  const n = Math.min(b.energy.length, b.low.length, b.onsets.length, b.mid.length)
  const indices = Array.from({ length: n }, (_, i) => i)
    .filter((i) => [b.energy[i], b.low[i], b.onsets[i], b.mid[i]].every(Number.isFinite))
    .sort((i, j) => (b.low[j] + b.onsets[j]) - (b.low[i] + b.onsets[i]))
    .slice(0, Math.ceil(n / 2))
  const mean = (v: readonly number[]) => indices.reduce((sum, i) => sum + v[i], 0) / Math.max(1, indices.length)
  return [mean(b.low), mean(b.onsets), mean(b.mid)]
}

function difference(a: readonly number[], b: readonly number[]) {
  return a.reduce((score, value, i) => score + Math.abs(value - b[i]), 0) / a.length
}

/** Verify the bounded candidate pool. Recommendation order stays the largest term, with a musical tie-breaker. */
export async function pickFixedTempoTracks<T extends Item>(input: PickInput<T>): Promise<T[]> {
  const unique = new Set<string>()
  const pool = input.items.filter((item) => {
    if (input.seen.has(item.ref) || unique.has(item.ref) || !input.canUse(item)) return false
    unique.add(item.ref)
    return true
  }).slice(0, MAX_CHECK)
  const seed = rhythmProfile(input.seed)
  const current = input.current ? rhythmProfile(input.current) : seed
  const out: { item: T; rank: number }[] = []
  for (let i = 0; i < pool.length && out.length < TEMPO_PREFETCH; i += TEMPO_PREFETCH) {
    if (!input.currentRun()) return []
    const group = await Promise.all(pool.slice(i, i + TEMPO_PREFETCH).map(async (item, j) => {
      input.seen.add(item.ref)
      const probe = await input.analysis(item.ref).catch(() => null)
      if (!probe || probe.ref !== item.ref) return
      const rate = fixedTempoRate(input.target, probe)
      if (rate === undefined) return
      const profile = rhythmProfile(probe)
      const rank = (i + j) / MAX_CHECK + 0.3 * difference(seed, profile) + 0.15 * difference(current, profile)
      return { item, rank }
    }))
    if (!input.currentRun()) return []
    for (const match of group) if (match) out.push(match)
  }
  return out.sort((a, b) => a.rank - b.rank).slice(0, TEMPO_PREFETCH).map((match) => match.item)
}
