import type { BlendAnalysis } from './analysis'

export interface FixedTempoTarget {
  readonly bpm: number
  readonly seedRef: string
  readonly seedRate: number
}

type TempoEvidence = Pick<BlendAnalysis, 'ref' | 'bpm' | 'bpmConf' | 'gridStable'>
const RATE_LIMIT = 0.06
const RATE_EPS = 1e-9

const reliable = (beat: TempoEvidence): boolean =>
  beat.gridStable && Number.isFinite(beat.bpm) && beat.bpm >= 60 && beat.bpm <= 200 && beat.bpmConf >= 0.6 && beat.bpmConf <= 1

export function makeFixedTempoTarget(seed: TempoEvidence, effectiveRate: number): FixedTempoTarget | undefined {
  if (!reliable(seed) || !(effectiveRate >= 0.5 && effectiveRate <= 2)) return
  const bpm = seed.bpm * effectiveRate
  if (Number.isFinite(bpm)) return { bpm, seedRef: seed.ref, seedRate: effectiveRate }
}

export function fixedTempoRate(target: FixedTempoTarget, beat: TempoEvidence): number | undefined {
  if (!reliable(beat) || !(Number.isFinite(target.bpm) && target.bpm > 0)) return
  if (beat.ref === target.seedRef) return target.seedRate >= 0.5 && target.seedRate <= 2 ? target.seedRate : undefined
  // No octave folding here: matching 75 to 150 from arithmetic alone loses the rhythm character.
  const rate = target.bpm / beat.bpm
  return Math.abs(rate - 1) <= RATE_LIMIT + RATE_EPS ? rate : undefined
}

export function pitchAtUserRate(linked: boolean, userRate: number, userPitch: number): number {
  return linked ? 12 * Math.log2(userRate) : userPitch
}
