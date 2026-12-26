import { frameAt, frameTimeMs, type Frames } from './features'
import type { Bars } from './structure'

// Один балл на такт (−1 — недостаточно наблюдений) и четыре бита сильных долей.
// Оцениваем положение атак по потоку, силу — по энергии следующего за атакой окна.
// Низ и середина. Одиночный хай-хэт не доказывает удвоение.
export function localPulse(f: Frames, starts: number[], barMs: number, kicks: number[]) {
  const pulse: number[] = [], accents: number[] = []
  const beat = barMs / 4
  const radius = Math.min(145, beat * .36)
  let floor = 0
  const flux = (i: number) => f.fluxLow[i] + .25 * f.fluxMid[i]
  for (let i = 0; i < f.count; i++) floor = Math.max(floor, flux(i) * .075)
  for (const start of starts) {
    let total = 0, hits = 0
    const strong = [0,0,0,0]
    for (let k = 0; k < 4; k++) {
      const t = start + k * beat
      const from = Math.max(1, Math.ceil(frameAt(t - radius)))
      const end = Math.min(f.count - 2, Math.floor(frameAt(t + radius)))
      let peak = floor, index = -1
      for (let i = from; i <= end; i++) {
        const v = flux(i)
        if (v > peak && v > flux(i - 1) && v >= flux(i + 1)) {
          peak = v
          index = i
        }
      }
      if (index < 0) continue
      const error = Math.abs(frameTimeMs(index) - t)
      hits++
      total += Math.min(1, Math.max(0, (90 - error) / 65))
      if (error <= 45) {
        for (let j = index; j <= Math.min(index + 2, f.count - 1); j++)
          strong[k] = Math.max(strong[k], f.low[j] + .2 * f.mid[j])
      }
    }
    // Промах больше радиуса поиска похож на тишину. Низкие атаки в трёх
    // разных четвертях за пределами доли отличают ушедший ритм от паузы.
    let outside = 0
    const mask = kicks[pulse.length]
    for (let k = 0; k < 4; k++) if ((mask >> (4 * k)) & 0xe) outside++
    pulse.push(hits >= 2 ? Math.round(100 * total / hits) : outside >= 3 ? 0 : -1)
    const threshold = .45 * Math.max(...strong)
    accents.push(strong.reduce((m, value, k) => value > threshold ? m | (1 << k) : m, 0))
  }
  return { pulse, accents }
}

function steady(bars: Bars, from: number, n: number) {
  if (!bars.pulse) return true
  let weak = 0
  for (let i = from; i < Math.min(from + n, bars.pulse.length); i++) {
    const value = bars.pulse[i]
    if (value < 0) continue
    if (value < 35 || (value < 60 && ++weak >= 2)) return false
  }
  return true
}

// Сравниваем одинаковое время в двух сетках. В быстром такте сильные 1 и 3
// должны совпадать с парой долей медленного. Все четыре равны — неоднозначно.
function octave(slow: Bars, s: number, fast: Bars, f: number, n: number) {
  if (!slow.accents || !fast.accents) return false
  let support = 0
  for (let i = 0; i < n; i++) {
    const slowPair = ((slow.accents[s + (i >> 1)] ?? 0) >> (2 * (i % 2))) & 3
    const mask = fast.accents[f + i]
    if (slowPair === 0 || !mask) continue
    if (mask === 10) return false
    if (mask === 5 && slowPair === 3) support++
  }
  return support >= 2
}

export function localSync(a: Bars, b: Bars, out: number, entry: number, bars: number, ratio: number) {
  if (!steady(a, out, bars) || !steady(b, entry, Math.ceil(bars * ratio))) return false
  if (ratio === 1 || (!a.pulse && !b.pulse)) return true
  return ratio === 2 ? octave(a, out, b, entry, bars * 2) : octave(b, entry, a, out, bars)
}
