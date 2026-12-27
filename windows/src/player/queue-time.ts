import type { TransitionPlan } from './blend/planner'

type Entry = Pick<TransitionPlan, 'bars' | 'inAtBar' | 'outMs' | 'endAMs' | 'inMs'>

/** Вход B заменяет конец A. Хвост эха и уже прозвучавшее вступление не добавляем второй раз.
 * Дальние пары ещё не спланированы, для них используем штатное перекрытие в реальном времени. */
export function queueWallMs(durations: readonly number[], rate: number, overlapMs: number, next?: Entry): number | null {
  if (!durations.length || !(rate > 0) || !Number.isFinite(rate)) return null
  let total = 0
  for (let i = 0; i < durations.length; i++) {
    const length = durations[i]
    if (!Number.isFinite(length) || length <= 0) return null
    total += length / rate
    if (!i) continue
    const from = durations[i - 1]
    if (i === 1 && next && next.bars > 0 && next.outMs >= 0 && next.endAMs >= next.outMs &&
        next.endAMs <= from && next.inMs >= 0 && next.inMs < length && next.inAtBar >= 0 && next.inAtBar <= next.bars) {
      const entry = next.outMs + (next.endAMs - next.outMs) * next.inAtBar / next.bars
      total -= (from - entry + next.inMs) / rate
    } else if (from >= 20_000) {
      total -= Math.min(Math.max(0, overlapMs), Math.min(from, length) / (2 * rate))
    }
  }
  return Number.isFinite(total) ? total : null
}

export function remainingClock(total: number, positionMs: number, rate: number): string {
  const seconds = Math.ceil(Math.max(0, total - Math.max(0, positionMs) / rate) / 1000)
  const parts = [Math.floor(seconds / 60) % 60, seconds % 60]
  if (seconds >= 3600) parts.unshift(Math.floor(seconds / 3600))
  return parts.map((v, i) => i ? String(v).padStart(2, '0') : String(v)).join(':')
}
