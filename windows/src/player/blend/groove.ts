// Карта низких атак. Один бит на шестнадцатую, одно число на такт.
// Средние энергии не определяют, в какой части такта начался ритм.
import { frameTimeMs, type Frames } from './features'
import type { Bars } from './structure'

export function kickMasks(f: Frames, starts: number[], barMs: number) {
  const masks = starts.map(() => 0)
  if (!starts.length || !(barMs > 0)) return masks
  let top = 0, rise = 0
  for (let i=0; i<f.count; i++) {
    top = Math.max(top, f.low[i])
    rise = Math.max(rise, f.fluxLow[i])
  }
  if (!(top > 0 && rise > 0)) return masks
  for (let i=1; i+2<f.count; i++) {
    const peak = f.fluxLow[i]
    if (peak < .24 * rise || peak <= f.fluxLow[i-1] || peak < f.fluxLow[i+1]) continue
    const energy = Math.max(f.low[i],f.low[i+1],f.low[i+2])
    if (energy < .04 * top || energy < .2 * Math.max(f.mid[i],f.mid[i+1],f.mid[i+2]) ||
        (i >= 2 && f.low[i-2] > .65 * energy)) continue
    const tick = Math.round((frameTimeMs(i) - starts[0]) * 16 / barMs)
    if (tick >= 0 && tick < 16 * starts.length) masks[tick >> 4] |= 1 << (tick & 15)
  }
  return masks
}

// Два удара не задают устойчивый рисунок. Соседние биты одной атаки объединяем.
// Возвращаем абсолютные позиции в шестнадцатых, включая конец последней серии.
export function groove(masks: number[], from: number, until: number) {
  const attacks: number[] = []
  let run: number[] = []
  for (let i = Math.max(0,from); i < Math.min(until,masks.length); i++) {
    for (let k = 0; k < 16; k++) {
      const t = i*16+k
      if (!(masks[i] & (1 << k)) || t >= until*16) continue
      const gap = t - (run.at(-1) ?? -16)
      if (gap < 2) continue
      if (gap > 8) run = []
      run.push(t)
      if (run.length === 3) attacks.push(...run)
      else if (run.length > 3) attacks.push(t)
    }
  }
  return attacks
}

export function guidedSwap(a: Bars, b: Bars, out: number, entry: number, n: number, ratio: number) {
  if (!a.kicks || !b.kicks || !(ratio > 0)) return
  const middle = n/2
  const incoming = groove(b.kicks,entry,entry+n*ratio+1).map(t => (t/16-entry)/ratio)
  if (!incoming.length) return
  const first = incoming[0]
  if (first > middle && a.low[out + Math.floor(middle)] >= .4) return Math.min(n-.25,first)
  const outgoing = groove(a.kicks,out,out+n)
  let target = middle
  if (outgoing.length) {
    const last = outgoing[outgoing.length-1]
    const after = (last + last - outgoing[outgoing.length-2])/16-out
    if (after >= middle-1 && after < middle) target = after
  }
  // Ближайшее устойчивое ослабление A около середины важнее номинальной середины.
  for (let i = Math.max(1,Math.ceil(middle-1)); i <= Math.min(n-1,middle+1); i++) {
    if (a.low[out+i-1] - a.low[out+i] > .3) { target = i; break }
  }
  const chosen = incoming.find(t => t >= target && t <= middle+1 && t <= n-.25)
  return chosen
}
