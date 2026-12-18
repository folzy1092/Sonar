// До 15 треков в капсуле. Каждую пятерку начинаем с двух давних любимых, двух открытий и одного случайного.
// От одного исполнителя — один трек, пока хватает выбора; «Никогда» (`wave.artist_prefs`) — мимо.
// Не хватило одной доли — добиваем остальными, пока есть подходящие треки.
// **Правила менять во всех местах** — iPhone `ios/Sonar/Core/Home/DailyCapsule.swift`, Android
// `core/home/DailyCapsule.kt`, общий пример `daily-capsule.fixture.json`.

import { duoKey, fnv1a, rng, shuffled, type DuoTrack } from './duo-mix'

export const CAPSULE_SIZE = 15
const GROUP_SIZE = 5
export const CAPSULE_STALE = 2
export const CAPSULE_NEAR = 2
export const CAPSULE_RANDOM = 1
/** Из скольких самых давних любимых выбираем. */
export const CAPSULE_STALE_WINDOW = 20

export type CapsuleSlot = 'stale' | 'near' | 'random'

export interface CapsuleItem {
  track: DuoTrack
  slot: CapsuleSlot
}

export interface CapsuleInput {
  /** День `YYYY-MM-DD` по местному времени. */
  day: string
  /** Любимые, самые давно игравшие первыми (не игравшие ни разу — в самом начале). */
  stale: readonly DuoTrack[]
  /** Новые треки соседей по карте (или похожих исполнителей), которые ещё не играли. */
  near: readonly DuoTrack[]
  /** Медиатека и история — для случайного. */
  pool: readonly DuoTrack[]
  /** Имена с «Никогда». */
  never: readonly string[]
}

export function capsuleSeed(day: string): string {
  return `capsule|${day}`
}

export function dailyCapsule(input: CapsuleInput): CapsuleItem[] {
  const never = new Set(input.never.map(duoKey).filter(Boolean))
  const ok = (t: DuoTrack) => !!t.ref && !never.has(duoKey(t.artist))
  const next = rng(fnv1a(capsuleSeed(input.day)))
  const stale = shuffled(input.stale.filter(ok).slice(0, CAPSULE_STALE_WINDOW), next)
  const near = shuffled(input.near.filter(ok), next)
  const pool = shuffled(input.pool.filter(ok), next)

  const out: CapsuleItem[] = []
  const refs = new Set<string>()
  const artists = new Set<string>()
  let end = GROUP_SIZE
  const take = (list: readonly DuoTrack[], slot: CapsuleSlot, limit: number, oneEach: boolean) => {
    let taken = 0
    for (const t of list) {
      if (out.length >= end || taken >= limit) return
      const k = duoKey(t.artist)
      if (refs.has(t.ref) || (oneEach && artists.has(k))) continue
      refs.add(t.ref)
      artists.add(k)
      out.push({ track: t, slot })
      taken++
    }
  }
  for (end = GROUP_SIZE; end <= CAPSULE_SIZE; end += GROUP_SIZE) {
    for (const oneEach of [true, false]) {
      take(stale, 'stale', CAPSULE_STALE, oneEach)
      take(near, 'near', CAPSULE_NEAR, oneEach)
      take(pool, 'random', CAPSULE_RANDOM, oneEach)
      take(stale, 'stale', GROUP_SIZE, oneEach)
      take(near, 'near', GROUP_SIZE, oneEach)
      take(pool, 'random', GROUP_SIZE, oneEach)
    }
    if (out.length < end) break
  }
  return out
}
