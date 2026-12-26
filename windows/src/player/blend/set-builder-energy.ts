// Общая шкала для всего сета, в том числе для промежутков между закреплениями.
import { trackEnergy } from './party-core'
import type { SetCurve, SetInput } from './set-builder'

export type SetEnergy = readonly [number, number, number]
export type EnergyTarget = (i: number) => number
export interface EnergyEdit {
  points: SetEnergy
  before: readonly string[]
  pins: ReadonlySet<string>
  rebuild: boolean
}

export function energySeed(curve: SetCurve): SetEnergy {
  switch (curve) {
    case 'rise': return [0, 50, 100]
    case 'fall': return [100, 50, 0]
    case 'wave': return [0, 100, 0]
    case 'flat': return [50, 50, 50]
  }
}

export function energyAt([a, b, c]: SetEnergy, index: number, count: number, lo: number, hi: number) {
  const t = Math.max(0, Math.min(1, index / Math.max(1, count - 1)))
  const level = t <= .5 ? a + (b - a) * (2 * t) : b + (c - b) * (2 * t - 1)
  return lo + (hi - lo) * level / 100
}

export function energyTargets(input: readonly SetInput[], points: SetEnergy, count: number): EnergyTarget | undefined {
  let lo = Infinity
  let hi = -Infinity
  for (const { bpm, loudness } of input) {
    if (bpm === null || loudness === null) continue
    const value = trackEnergy({ bpm, loudness })
    lo = Math.min(lo, value)
    hi = Math.max(hi, value)
  }
  if (lo > hi || !count) return
  return i => energyAt(points, i, count, lo, hi)
}
