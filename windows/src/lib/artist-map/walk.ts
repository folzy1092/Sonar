// «Прогулка» по карте исполнителей: Sonar Mix идёт от выбранного исполнителя по соседям.
// Чистые правила хода — без Svelte и сети; плеер и подгрузка треков — `player/artist-walk.svelte.ts`.
// Те же правила на iPhone (без карты, соседи — «похожие» сервиса) — `Core/Library/ArtistWalk.swift`:
// **менять в обоих местах**.
import type { Track } from '../api'
import type { MapGraph, MapNode } from './api'
import { artistRef, connections } from './graph'

/** Треков с одной остановки. */
export const WALK_PER_STOP = 4

/** Можно ли сыграть исполнителя: он в медиатеке или у него есть страница в сервисе. */
export function walkable(node: MapNode): boolean {
  return node.discovered || !!artistRef(node)
}

/** Следующая остановка: самый сильный ещё не пройденный сосед последней остановки;
 *  у неё таких нет — идём назад по маршруту. `null` — идти некуда, прогулка кончилась. */
export function nextStop(graph: MapGraph, trail: readonly string[], visited: ReadonlySet<string>): string | null {
  for (let i = trail.length - 1; i >= 0; i--) {
    const next = connections(graph, trail[i]).find((c) => !visited.has(c.node.key) && walkable(c.node))
    if (next) return next.node.key
  }
  return null
}

/** Треки остановки: без уже сыгранных, повторов, недоступных и того, что отсеял `skip` (👎, «Никогда»),
 *  не больше `limit`. */
export function pickStopTracks(
  tracks: readonly Track[],
  served: ReadonlySet<string>,
  skip: (t: Track) => boolean = () => false,
  limit = WALK_PER_STOP,
): Track[] {
  const seen = new Set(served)
  const out: Track[] = []
  for (const t of tracks) {
    if (out.length >= limit) break
    if (seen.has(t.ref) || t.available === false || skip(t)) continue
    seen.add(t.ref)
    out.push(t)
  }
  return out
}
