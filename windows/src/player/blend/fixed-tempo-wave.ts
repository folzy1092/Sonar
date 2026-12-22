import type { BlendAnalysis } from './analysis'

const MAX_CHECK = 12
export const TEMPO_PREFETCH = 3

/** The mix follows the recording, not the listener's speed slider. */
export function naturalBpm(a: BlendAnalysis): number | null {
  return a.gridStable && Number.isFinite(a.bpm) && a.bpm > 0 && a.bpmConf >= 0.6 && a.bpmConf <= 1 ? a.bpm : null
}

export function soundProfile(a: BlendAnalysis) {
  const { onsets, low, mid, energy } = a.bars
  const n = Math.min(onsets.length, low.length, mid.length, energy.length)
  if (!n) return
  const mean = (xs: number[]) => xs.slice(0, n).reduce((sum, x) => sum + x, 0) / n
  const attack = mean(onsets), bass = mean(low), body = mean(mid), power = mean(energy)
  const change = onsets.slice(1, n).reduce((sum, x, i) => sum + Math.abs(x - onsets[i]), 0) / Math.max(1, n - 1)
  if (![attack, bass, body, power, change].every(x => x >= 0 && x <= 1) || power <= 0) return
  return { attack, bass, body, power, change, bpm: naturalBpm(a) }
}

type Sound = NonNullable<ReturnType<typeof soundProfile>>
function distance(a: Sound, b: Sound) {
  return 0.35 * Math.abs(a.attack - b.attack) + 0.25 * Math.abs(a.bass - b.bass) +
    0.15 * Math.abs(a.body - b.body) + 0.1 * Math.abs(a.power - b.power) + 0.15 * Math.abs(a.change - b.change)
}

/** Lower is closer. No doubling/halving. Keep the original anchor even after many small steps. */
export function soundRank(seed: Sound, current: Sound, candidate: Sound): number | undefined {
  const sound = distance(seed, candidate)
  const gap = (a: Sound) => a.bpm && candidate.bpm ? Math.abs(Math.log2(a.bpm / candidate.bpm)) : 0.12
  if (sound > 0.22 || gap(seed) > 0.45 || gap(current) > 0.35) return
  return sound + 0.2 * distance(current, candidate) + 0.2 * gap(seed) + 0.3 * gap(current)
}

interface PickInput<T extends { ref: string }> {
  seed: BlendAnalysis
  current?: BlendAnalysis
  items: readonly T[]
  seen: Set<string>
  canUse: (item: T) => boolean
  analysis: (ref: string) => Promise<BlendAnalysis | null>
  currentRun: () => boolean
  ready?: (items: T[]) => void
}

export async function pickFixedTempoTracks<T extends { ref: string }>(input: PickInput<T>): Promise<T[]> {
  const seed = soundProfile(input.seed)
  if (!seed) return []
  const current = (input.current && soundProfile(input.current)) || seed
  const unique = new Set<string>()
  const pool = input.items.filter((item) => {
    if (input.seen.has(item.ref) || unique.has(item.ref) || !input.canUse(item)) return false
    unique.add(item.ref)
    return true
  }).slice(0, MAX_CHECK)
  const out: { item: T; rank: number; index: number }[] = []
  const ranked = () => out.sort((a,b) => a.rank - b.rank || a.index - b.index).map(m => m.item)
  for (let i = 0; i < pool.length; i += TEMPO_PREFETCH) {
    if (!input.currentRun()) return []
    await Promise.all(pool.slice(i, i + TEMPO_PREFETCH).map(async (item, j) => {
      const probe = await input.analysis(item.ref).catch(() => null)
      if (!input.currentRun()) return
      if (!probe || probe.ref !== item.ref) { input.seen.add(item.ref); return }
      const profile = soundProfile(probe)
      const rank = profile && soundRank(seed, current, profile)
      if (rank === undefined) { input.seen.add(item.ref); return }
      out.push({ item, rank, index: i + j })
      input.ready?.(ranked())
    }))
    if (!input.currentRun()) return []
    if (out.length) break
  }
  return ranked()
}
