import type { Bars, Phrase } from './structure'

export const sectionRoles = ['intro', 'verse', 'build', 'chorus', 'break', 'outro', 'unknown'] as const
export interface Section {
  bar: number
  role: typeof sectionRoles[number]
  confidence: number
}

// Сравниваем те же части двух фраз. Нормируем хрому внутри такта, отдельно
// учитываем изменение энергии и плотности. Похожей громкости самой по себе мало.
function repeatDistance(bars: Bars, chroma: Float32Array[], a: number, b: number, n: number) {
  let total = 0, known = 0
  for (let k = 0; k < n; k++) {
    const x = chroma[a+k], y = chroma[b+k]
    let aa = 0, bb = 0, ab = 0
    for (let j = 0; j < 12; j++) {
      aa += x[j] * x[j]
      bb += y[j] * y[j]
      ab += x[j] * y[j]
    }
    if (aa <= 0 || bb <= 0) continue
    total += 1 - ab / Math.sqrt(aa * bb) + .5 * Math.abs(bars.energy[a+k] - bars.energy[b+k]) +
      .4 * Math.abs(bars.onsets[a+k] - bars.onsets[b+k])
    known++
  }
  return known >= n * .75 ? total / known : Infinity
}

export function sectionsOf(bars: Bars, chroma: Float32Array[], phrases: Phrase[]): Section[] {
  const spans = phrases.map(({bar}, i) => {
    const end = phrases[i+1]?.bar ?? bars.energy.length
    const n = end - bar
    let level = 0, rises = 0
    for (let j = bar; j < end; j++) {
      level += .55 * bars.energy[j] + .25 * bars.onsets[j] + .2 * bars.low[j]
      if (j > bar && bars.energy[j] > bars.energy[j-1]) rises++
    }
    return { bar, n, level: level / n, rises, change: bars.energy[end-1] - bars.energy[bar] }
  })
  const peak = spans.reduce((top, x) => Math.max(top, x.level), 0)
  const ambiguous = (bar: number): Section => ({ bar, role: 'unknown', confidence: 0 })
  const out = spans.map(x => ambiguous(x.bar))
  if (spans.length < 3 || peak < .1) return out
  const repeats = spans.map(() => 0)
  for (let i = 0; i < spans.length; i++) {
    const x = spans[i]
    if (x.n < 4) continue
    if (x.level < .42 * peak) {
      if (i === 0 || i === spans.length - 1) {
        out[i] = { bar:x.bar, role:i === 0 ? 'intro' : 'outro', confidence:.85 }
      } else if (spans[i-1].level > .5 * peak && spans[i+1].level > .5 * peak) {
        out[i] = { bar:x.bar, role:'break', confidence:.8 }
      }
    } else if (x.change >= .25 * peak && x.rises >= .6 * (x.n - 1) && spans[i+1]?.level >= x.level) {
      out[i] = { bar:x.bar, role:'build', confidence:.8 }
    } else {
      // Ограничиваем стоимость для длинных записей. Соседний кусок петли не считается повтором.
      for (let j = Math.max(0, i - 32); j <= i - 2; j++) {
        const y = spans[j]
        if (y.n !== x.n || out[j].role !== 'unknown' || Math.abs(y.level - x.level) > .12 * peak) continue
        const distance = repeatDistance(bars, chroma, x.bar, y.bar, x.n)
        if (distance > .15) continue
        const score = Math.round(Math.min(.95, .9 - distance) * 100) / 100
        repeats[i] = Math.max(repeats[i], score)
        repeats[j] = Math.max(repeats[j], score)
      }
    }
  }
  const loud = spans.some((x,i) => repeats[i] && x.level >= .82 * peak)
  const low = spans.some((x,i) => repeats[i] && x.level >= .42 * peak && x.level <= .72 * peak)
  if (loud && low) for (const [i, x] of spans.entries()) {
    if (!repeats[i]) continue
    if (x.level >= .82 * peak) out[i] = { bar:x.bar, role:'chorus', confidence:repeats[i] }
    else if (x.level >= .42 * peak && x.level <= .72 * peak)
      out[i] = { bar:x.bar, role:'verse', confidence:repeats[i] }
  }
  return out
}

// Разовая кульминация не обязана повторяться, как припев. Одного удара мало.
export function climaxEnd(energy: number[], phrases: Phrase[], stable: boolean) {
  if (!stable) return 0
  let end = 0
  for (const {bar, kind} of phrases) {
    if (kind !== 'drop' || bar < 2 || bar + 1 >= energy.length) continue
    const floor = Math.min(energy[bar], energy[bar+1])
    const before = (energy[bar-2] + energy[bar-1]) / 2
    if (floor >= .7 && floor >= before + .2) end = Math.max(end, bar + 2)
  }
  return end
}

/** Неизвестный участок оставляет прежнюю оценку. Уверенный припев или пауза
 * в отрезанной части снижают её и при попадании в самое начало фразы. */
export function cutFactor(sections: Section[] | undefined, anchor: number, end: number) {
  if (!sections || anchor >= end) return 1
  for (let i = sections.length - 1; i >= 0; i--) {
    const s = sections[i]
    if ((sections[i+1]?.bar ?? end) <= anchor) break
    if (s.confidence >= .7 && (s.role === 'chorus' || s.role === 'break')) return .15
  }
  return 1
}
