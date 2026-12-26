// Офлайн-режим (`docs/OFFLINE.md`): чистые помощники для экранов и плеера — без Tauri, проверяются тестами.
// Что доступно, знает Rust (`offline_refs`: кэш треков, локальные файлы, двойники из кэша); здесь только фильтры.

import { matcher, NO_MATCH, trackFields } from './search-match'
import { sizedCover } from './cover-size'

interface TrackLike {
  ref: string
  title: string
  artist: string
  album?: { title: string } | null
}

/** Трек играет без сети. Режим выключен — играет всё. */
export function isAvailable(ref: string, on: boolean, refs: ReadonlySet<string>): boolean {
  return !on || refs.has(ref)
}

/** Только то, что играет без сети (порядок тот же). */
export function availableOnly<T extends { ref: string }>(tracks: readonly T[], on: boolean, refs: ReadonlySet<string>): T[] {
  return on ? tracks.filter((t) => refs.has(t.ref)) : [...tracks]
}

/** Без повторов по ref, первый встреченный остаётся. */
export function uniqueByRef<T extends { ref: string }>(tracks: readonly T[]): T[] {
  const seen = new Set<string>()
  return tracks.filter((t) => !seen.has(t.ref) && (seen.add(t.ref), true))
}

/** Для каждого ранга достаточно первых limit разных ref. Более точное название
 * того же ref может встретиться в конце и должно вытеснить старую версию. */
function offlineMatches<T extends TrackLike>(query: string, limit: number) {
  const score = matcher(query)
  const groups: Map<string,T>[] = []
  return {
    add(item: T) {
      const rank = score(trackFields(item))
      if (rank === NO_MATCH) return false
      const group = groups[rank] ??= new Map()
      if (group.size < limit && !group.has(item.ref)) group.set(item.ref, item)
      return rank === 0 && group.size >= limit
    },
    done() {
      const found = new Map<string,T>()
      for (const group of groups) {
        if (!group) continue
        for (const [ref, item] of group) {
          if (!found.has(ref)) found.set(ref, item)
          if (found.size >= limit) return [...found.values()]
        }
      }
      return [...found.values()]
    },
  }
}

export function searchOffline<T extends TrackLike>(pool: readonly T[], query: string, limit: number): T[] {
  if (!query.trim() || !(limit >= 1)) return []
  const rank = offlineMatches<T>(query, Math.floor(limit))
  for (const t of pool) if (rank.add(t)) break
  return rank.done()
}

// В WebView с приоритетной очередью не накапливаем задержку вложенных таймеров.
function releaseUi(): Promise<void> {
  const { scheduler } = globalThis as typeof globalThis & { scheduler?: { yield?: () => Promise<void> } }
  return scheduler?.yield?.() ?? new Promise<void>(resolve => setTimeout(resolve, 0))
}

/** Даём обработать ввод и смену профиля до следующей части большой библиотеки. */
export async function searchOfflineAsync<T extends TrackLike>(pool: readonly T[], query: string, limit: number,
  current: () => boolean, yieldUi = releaseUi): Promise<T[] | undefined> {
  if (!current()) return
  if (pool.length < 2048 || !query.trim() || !(limit >= 1)) return searchOffline(pool,query,limit)
  const rank = offlineMatches<T>(query, Math.floor(limit))
  let started = performance.now()
  for (let i = 0; i < pool.length; i++) {
    if (rank.add(pool[i])) break
    if ((i & 511) !== 511 || ((i & 4095) !== 4095 && performance.now() - started < 6)) continue
    await yieldUi()
    if (!current()) return
    started = performance.now()
  }
  return rank.done()
}

/** Автопродолжение без сети: случайные доступные треки, которых нет в очереди и которые не «не нравится». */
export function autoplayFromPool<T extends { ref: string }>(
  pool: readonly T[],
  inQueue: ReadonlySet<string>,
  disliked: (ref: string) => boolean,
  n: number,
  rand: () => number = Math.random,
): T[] {
  const left = uniqueByRef(pool).filter((t) => !inQueue.has(t.ref) && !disliked(t.ref))
  // Фишер — Йетс на копии
  const out = [...left]
  for (let i = out.length - 1; i > 0; i--) {
    const j = Math.floor(rand() * (i + 1))
    ;[out[i], out[j]] = [out[j], out[i]]
  }
  return out.slice(0, n)
}

const LOCAL_HOSTS = new Set(['127.0.0.1', 'localhost', '[::1]'])

/**
 * Адрес картинки для `<img>`: в офлайне чужой адрес (CDN обложек, аватары) уходит на локальный `/cover`
 * (`stream.rs`) — он отдаёт файл из кэша на диске, а без кэша отвечает ошибкой, не выходя в сеть.
 * Порт ещё не известен — `undefined`: картинки нет, запроса тоже. Локальное, `data:`, `blob:` и ресурсы
 * сборки — как есть. `px` — сколько пикселей картинки нужно блоку (0 — исходная).
 */
export function imageSrc(url: string | null | undefined, on: boolean, port: number | null, px = 0): string | undefined {
  if (!url) return undefined
  // в сети — обложка под размер блока (`cover-size.ts`); в офлайне на диске лежит исходная, её и берём
  if (!on) return px > 0 ? sizedCover(url, px) : url
  let parsed: URL
  try {
    parsed = new URL(url)
  } catch {
    return url
  }
  if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') return url
  if (LOCAL_HOSTS.has(parsed.hostname)) return url
  if (port == null) return undefined
  return `http://127.0.0.1:${port}/cover?u=${encodeURIComponent(url)}`
}

/** Событие сети браузера и что Sonar знает в этот момент. */
export interface NetworkEvent {
  kind: 'offline' | 'online'
  /** Офлайн-режим уже включён. */
  modeOn: boolean
  /** `general.offline_suggest`. */
  enabled: boolean
}

/**
 * Предложить ли офлайн-режим, когда пропала сеть: одна плашка на одну пропажу (`shown` — уже предлагали),
 * сеть вернулась — счёт сначала. Сам режим отсюда никогда не включается.
 */
export function suggestOnNetwork(shown: boolean, e: NetworkEvent): { shown: boolean; show: boolean } {
  if (e.kind === 'online') return { shown: false, show: false }
  if (shown || e.modeOn || !e.enabled) return { shown, show: false }
  return { shown: true, show: true }
}
