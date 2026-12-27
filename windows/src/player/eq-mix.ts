// Вся примерка считается заново из двух снимков, без накопления округлений ползунка.
type Curve = { name: string; gains: number[] }
export type MixSide = 'A' | 'B'
export interface EqMix {
  original: number[]
  revision: number
  entry: string | number | undefined
  side: MixSide
  amount: number
  A: Curve
  B: Curve
}

export function startMix(gains: number[], name: string, revision: number, entry: EqMix['entry']): EqMix {
  return {
    original: gains.slice(), revision, entry, side: 'B', amount: 0,
    A: { name, gains: gains.slice() }, B: { name, gains: gains.slice() },
  }
}

export function mixGains({ A, B }: EqMix, amount: number) {
  if (amount <= 0 || !Number.isFinite(amount)) return A.gains.slice()
  if (amount >= 100) return B.gains.slice()
  // Линейная интерполяция в дБ. Округление и сглаживание — в фильтрах Equalizer.
  return A.gains.map((a, i) => (a * (100 - amount) + B.gains[i] * amount) / 100)
}
