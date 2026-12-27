// Очередь без побочных эффектов: порядок (обычный или перемешанный) и переходы.
// Отдельно от движка, чтобы проверять тестами (queue.test.ts).
// Менять во всех местах: Windows (этот файл), iOS (`Playback/Queue.swift`), Android (`playback/Queue.kt`).
import { saveOrigins, type SavedOrigin } from './playlist-queue'
import type { Repeat } from '../lib/api'

/** Порядок индексов треков. При перемешивании текущий трек остаётся первым. */
export function makeOrder(length: number, current: number, shuffle: boolean, rand = Math.random): number[] {
  const order = Array.from({ length }, (_, i) => i)
  if (!shuffle || length < 2) return order
  const rest = order.filter((i) => i !== current)
  for (let i = rest.length - 1; i > 0; i--) {
    const j = Math.floor(rand() * (i + 1))
    ;[rest[i], rest[j]] = [rest[j], rest[i]]
  }
  return [current, ...rest]
}

/**
 * Следующая позиция в порядке. `manual` — нажали «вперёд» (повтор трека не держит).
 * null — очередь кончилась.
 */
export function nextPos(pos: number, length: number, repeat: Repeat, manual: boolean): number | null {
  if (length === 0) return null
  if (repeat === 'one' && !manual) return pos
  if (pos + 1 < length) return pos + 1
  return repeat === 'off' ? null : 0
}

/** Куда перескочить, когда трек сам не играет (Spotify без резервного сервиса): дальше по очереди,
 *  как ручное «следующий» (повтор одного трека не держит). `skips` — сколько таких треков подряд уже
 *  пропущено: когда пропущена вся очередь, `null` — остановиться, а не крутиться по кругу. */
export function fallbackSkipPos(pos: number, length: number, repeat: Repeat, skips: number): number | null {
  if (skips >= length) return null
  const p = nextPos(pos, length, repeat, true)
  return p === pos ? null : p
}

/** «Назад»: на первой позиции порядка остаёмся на ней (плеер лишь перематывает трек в начало) —
 *  при любом повторе; на конец очереди (там похожие автоплея) не разворачиваемся. */
export function prevPos(pos: number, _length: number, _repeat: Repeat): number {
  return pos > 0 ? pos - 1 : 0
}

/** Что сохраняем рядом с состоянием плеера: порядок игры (индексы в `queue` сохранённого состояния) и отметки автоплея.
 *  Позиция и текущий трек берутся из состояния (`queue_index`, `ref`), поэтому настройка пишется только при смене
 *  порядка или отметок, а не на каждом треке. */
export interface QueueExtra {
  order: number[]
  auto: string[]
  /** Настройка и player_state могут приходить по отдельности. Сверяем и индекс, и ref. */
  auto_entries?: [number, string][]
  manual_entries?: [number, string][]
  playlist_entries?: SavedOrigin[]
}

export const QUEUE_EXTRA_KEY = 'player.queue_extra'

/** Для старых версий сохраняем только однозначные ref. Иначе выключение автоплея удалит ручной дубль. */
export function uniqueAutoIndices(refs: readonly string[], auto: Iterable<string>): Set<number> {
  const candidates = new Set(auto)
  const seen = new Map<string, number>()
  refs.forEach((ref, i) => {
    if (candidates.has(ref)) seen.set(ref, seen.has(ref) ? -1 : i)
  })
  return new Set([...seen.values()].filter(i => i >= 0))
}

export function queueExtra(
  order: number[], autoRefs: Iterable<string>, tracks?: readonly { ref: string }[], indices?: ReadonlySet<number>,
  manual?: ReadonlySet<number>,
): QueueExtra {
  const extra: QueueExtra = { order: [...order], auto: [...autoRefs] }
  const origins = tracks && saveOrigins(tracks)
  if (origins?.length) extra.playlist_entries = origins
  if (tracks && indices) {
    extra.auto_entries = []
    for (const i of indices) if (tracks[i]) extra.auto_entries.push([i, tracks[i].ref])
  }
  if (tracks && manual?.size) {
    extra.manual_entries = []
    for (const i of manual) if (tracks[i]) extra.manual_entries.push([i, tracks[i].ref])
  }
  return extra
}

/**
 * Сохранённое → порядок, позиция и отметки автоплея для восстановленных `tracks`.
 * `queue` / `queueIndex` — очередь и индекс текущего из сохранённого состояния; `tracks` — то, что из неё вернулось
 * (часть могла выпасть: нет в кэше, офлайн). Нет сохранённого порядка или он не сходится (длина, индексы, выпал
 * текущий) — как раньше: заново `makeOrder`, отметок нет.
 */
export function restoreQueue(
  tracks: { ref: string }[],
  queue: string[],
  queueIndex: number | null,
  shuffle: boolean,
  extra: Partial<QueueExtra> | null | undefined,
  rand = Math.random,
): { order: number[]; pos: number; autoRefs: Set<string>; autoIndices: Set<number>; manualIndices: Set<number> } {
  // Карточки приходят в сохранённом порядке за вычетом отсутствующих ref.
  // Даже без queue_extra индекс из player_state различает два вхождения одной песни.
  const map = new Map<number, number>()
  let j = 0
  queue.forEach((ref, i) => {
    if (tracks[j]?.ref === ref) map.set(i, j++)
  })
  const saved = queueIndex === null ? undefined : queue[queueIndex]
  const byRef = saved === undefined ? -1 : tracks.findIndex((t) => t.ref === saved)
  const mapped = j === tracks.length && queueIndex !== null ? map.get(queueIndex) : undefined
  const current = mapped ?? Math.max(0, byRef)
  const fallback = () => ({
    order: makeOrder(tracks.length, current, shuffle, rand),
    pos: shuffle ? 0 : current,
    autoRefs: new Set<string>(),
    autoIndices: new Set<number>(),
    manualIndices: new Set<number>(),
  })
  if (mapped === undefined || !Array.isArray(extra?.order) || extra.order.length !== queue.length) return fallback()
  const order: number[] = []
  for (const i of extra.order) {
    const k = map.get(i)
    if (k !== undefined) order.push(k) // выпавшие из кэша просто пропадают
  }
  if (order.length !== tracks.length || new Set(order).size !== order.length) return fallback()
  const pos = order.indexOf(current)
  if (pos < 0) return fallback()
  const indices = (entries: unknown) => {
    const restored = new Set<number>()
    if (Array.isArray(entries)) for (const pair of entries) {
      if (!Array.isArray(pair) || pair.length !== 2) continue
      const k = map.get(pair[0])
      if (k !== undefined && tracks[k].ref === pair[1]) restored.add(k)
    }
    return restored
  }
  const manualIndices = indices(extra.manual_entries)
  const autoIndices = indices(extra.auto_entries)
  if (extra.auto_entries === undefined) {
    for (const i of uniqueAutoIndices(queue, Array.isArray(extra.auto) ? extra.auto : [])) {
      const k = map.get(i)
      if (k !== undefined) autoIndices.add(k)
    }
  }
  for (const i of manualIndices) autoIndices.delete(i)
  const autoRefs = new Set([...autoIndices].map(i => tracks[i].ref))
  return { order, pos, autoRefs, autoIndices, manualIndices }
}

/** Засчитать прослушивание: дослушал хотя бы до min(30 с, половины трека) — SPEC §3.8. */
export const countsAsPlay = (listenedMs: number, durationMs: number) =>
  listenedMs >= Math.min(30_000, durationMs > 0 ? durationMs / 2 : 30_000)

export const nextRepeat = (r: Repeat): Repeat => (r === 'off' ? 'all' : r === 'all' ? 'one' : 'off')

/**
 * Вставить трек в очередь: `next` — сразу после текущего, иначе в конец.
 * Трек дописывается в конец списка треков; меняется только порядок.
 */
export function enqueue(order: number[], pos: number, newIndex: number, next: boolean): number[] {
  if (!order.length) return [newIndex]
  const out = order.slice()
  out.splice(next ? pos + 1 : out.length, 0, newIndex)
  return out
}

/** Вставить индекс в порядок на место `at` (свои «В очередь» встают перед похожими автоплея). */
export function enqueueAt(order: number[], at: number, newIndex: number): number[] {
  const out = order.slice()
  out.splice(Math.max(0, Math.min(at, out.length)), 0, newIndex)
  return out
}

/**
 * Убрать из очереди ещё не игравшие треки (после `pos`), подходящие под `drop`, — например,
 * похожие автоплея, когда его выключили. Треки вычёркиваются и из списка, индексы порядка
 * пересчитываются; текущий и сыгранные не трогаются, `pos` не меняется. `keep` — сколько
 * ближайших к текущему не игравших треков оставить в любом случае (волна после серии пропусков
 * не опустошает «Далее» совсем). `dropped` — убранные треки в порядке очереди.
 */
export function dropUpcoming<T>(
  tracks: T[],
  order: number[],
  pos: number,
  drop: (t: T) => boolean,
  keep = 0,
): { tracks: T[]; order: number[]; dropped: T[] } {
  const goneOrder = order.slice(pos + 1 + keep).filter((i) => drop(tracks[i]))
  const gone = new Set(goneOrder)
  if (!gone.size) return { tracks, order, dropped: [] }
  const remap = new Map<number, number>()
  const kept: T[] = []
  tracks.forEach((t, i) => {
    if (gone.has(i)) return
    remap.set(i, kept.length)
    kept.push(t)
  })
  return {
    tracks: kept,
    order: order.filter((i) => !gone.has(i)).map((i) => remap.get(i)!),
    dropped: goneOrder.map((i) => tracks[i]),
  }
}

/** Весь диапазон вставляется за один проход, без копирования длинной очереди для каждой песни. */
export function insertBatch(order: readonly number[], at: number, first: number, count: number) {
  const end = Math.max(0, Math.min(at, order.length))
  const batch = Array.from({ length: count }, (_, i) => first + i)
  return order.slice(0, end).concat(batch, order.slice(end))
}

/** Меню могло остаться открытым, пока сменилась позиция или сама очередь. */
export function upcomingIndex(order: readonly number[], pos: number, ids: readonly number[], id: number) {
  const index = ids.indexOf(id)
  return index >= 0 && order.indexOf(index) > pos ? index : undefined
}
