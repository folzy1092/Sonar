// Локальное замечание для одной упорядоченной пары. Оно выбирает среди уже допустимых
// вариантов «Авто», не меняет исходные баллы, настройки и ограничения планировщика.
import type { BlendAnalysis } from './analysis'
import { curvesFor, paramsAt } from './curves'
import type { TransitionPlan } from './planner'

export const ISSUES = ['entry', 'voice', 'bass', 'tempo', 'length'] as const
export type Issue = (typeof ISSUES)[number]
export interface PairNote {
  reason: Issue
  inMs: number
  outMs: number
}
export interface PairBinding {
  key: string
  current: () => boolean
  note?: PairNote
}
export interface PairFeedback {
  binding: PairBinding
  baseline: TransitionPlan
  plan: TransitionPlan
  manual: boolean
}

// Не жертвуем соответствием тональности, длине и фразам ради одной оценки.
const MAX_SCORE_GAP = 0.08

/** Конкуренция низких частот на реально открытых деках. Оцениваем каждую восьмую такта,
 * с поправкой на огибающую, изолятор и фильтр. При разной скорости такты B идут иначе. */
function bassConflict(plan: TransitionPlan, a: BlendAnalysis, b: BlendAnalysis) {
  const curves = curvesFor(plan, 24_000)
  const ratio = plan.sync ? plan.beatRatio : plan.tempoB / plan.tempoA
  const barAt = (analysis: BlendAnalysis, ms: number) =>
    Math.round(((ms - analysis.firstBeatMs) / analysis.beatMs - analysis.downbeat) / 4)
  const startA = barAt(a, plan.outMs), startB = barAt(b, plan.inMs)
  let peak = 0
  for (let bar = plan.inAtBar + 1 / 16; bar < curves.promoteBar; bar += 1 / 8) {
    const d = paramsAt(curves, bar)
    const low = (level: number, deck: typeof d.a) =>
      level * deck.gain * 10 ** (deck.low / 20) * Math.min(1, 100 / deck.hpHz)
    peak = Math.max(peak, Math.min(
      low(a.bars.low[startA + Math.floor(bar)] ?? 0, d.a),
      low(b.bars.low[startB + Math.floor((bar - plan.inAtBar) * ratio)] ?? 0, d.b),
    ))
  }
  return peak
}

/** Выбор только среди подходящих сейчас вариантов. При равенстве остаётся исходный порядок. */
export function preferForPair(fits: TransitionPlan[], note: PairNote, a: BlendAnalysis, b: BlendAnalysis,
    overlapMs: (plan: TransitionPlan) => number): TransitionPlan {
  const first = fits[0]
  function cost(p: TransitionPlan) {
    switch (note.reason) {
      // Если первое слово не позволяет сдвинуть B, ищем другой выход из A.
      case 'entry': return p.inMs !== note.inMs ? 0 : p.outMs !== note.outMs ? 1 : 2
      case 'voice': return 1 - p.parts.vocal
      case 'bass': return bassConflict(p, a, b)
      case 'tempo': return p.sync ? Math.abs(Math.log2(p.tempoA * p.beatRatio / p.tempoB)) : 0
      case 'length': return overlapMs(p)
    }
  }
  let best = first, lowest = cost(first)
  for (const p of fits.slice(1)) {
    if (p.timingReason !== first.timingReason || first.score - p.score > MAX_SCORE_GAP) continue
    const value = cost(p)
    if (value < lowest - 1e-6) { best = p; lowest = value }
  }
  return best
}
