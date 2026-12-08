// «Капсула дня»: пять треков на сегодня — два любимых, которые давно не играли, два новых от соседей по карте
// исполнителей, один случайный из медиатеки. Меняется в полночь по местному времени (сид — дата).
// От одного исполнителя — один трек, пока хватает выбора; «Никогда» (`wave.artist_prefs`) — мимо.
// Не хватило одной доли — добиваем остальными, чтобы треков было пять.
// **Правила менять во всех местах** — iPhone `ios/Sonar/Core/Home/DailyCapsule.swift`, Android
// `core/home/DailyCapsule.kt`, общий пример `daily-capsule.fixture.json`.

import { duoKey, fnv1a, rng, shuffled, type DuoTrack } from './duo-mix'

export const CAPSULE_SIZE = 5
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
  const take = (list: readonly DuoTrack[], slot: CapsuleSlot, limit: number, oneEach: boolean) => {
    let taken = 0
    for (const t of list) {
      if (out.length >= CAPSULE_SIZE || taken >= limit) return
      const k = duoKey(t.artist)
      if (refs.has(t.ref) || (oneEach && artists.has(k))) continue
      refs.add(t.ref)
      artists.add(k)
      out.push({ track: t, slot })
      taken++
    }
  }
  take(stale, 'stale', CAPSULE_STALE, true)
  take(near, 'near', CAPSULE_NEAR, true)
  take(pool, 'random', CAPSULE_RANDOM, true)
  for (const oneEach of [true, false]) {
    take(stale, 'stale', CAPSULE_SIZE, oneEach)
    take(near, 'near', CAPSULE_SIZE, oneEach)
    take(pool, 'random', CAPSULE_SIZE, oneEach)
  }
  return out
}
