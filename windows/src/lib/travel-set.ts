// «Набор в дорогу» (идея владельца 2026-11-22 №4): скачать заранее треки на N часов — половина из Sonar Mix (свежее),
// половина из Любимых (знакомое), по очереди, без повторов и без уже скачанного, пока не наберётся время.
// Зеркало iPhone — `ios/Sonar/Core/Storage/TravelSet.swift`: правила менять в обоих местах.
import type { Track } from './api'

export const TRAVEL_HOURS = [1, 2, 4, 8] as const
/** Трек без длины считаем средним — 3,5 минуты. */
const FALLBACK_MS = 210_000

/** Подборка на `hours` часов: чередуем волну и Любимые; скачанное (`have`) и недоступное не берём. */
export function travelSet(wave: readonly Track[], liked: readonly Track[], hours: number, have: ReadonlySet<string>): Track[] {
  const goal = hours * 3_600_000
  const out: Track[] = []
  const seen = new Set<string>()
  let total = 0
  const pools = [wave.filter(ok), liked.filter(ok)]
  const idx = [0, 0]
  function ok(t: Track) {
    return t.available && !have.has(t.ref)
  }
  for (let turn = 0; total < goal && (idx[0] < pools[0].length || idx[1] < pools[1].length); turn++) {
    const p = turn % 2
    const pool = pools[p].length > idx[p] ? p : 1 - p
    const t = pools[pool][idx[pool]++]
    if (!t || seen.has(t.ref)) continue
    seen.add(t.ref)
    out.push(t)
    total += t.duration_ms > 0 ? t.duration_ms : FALLBACK_MS
  }
  return out
}

/** Сколько часов набралось — для тоста. */
export function setHours(list: readonly Track[]): number {
  return Math.round((list.reduce((s, t) => s + (t.duration_ms > 0 ? t.duration_ms : FALLBACK_MS), 0) / 3_600_000) * 10) / 10
}
