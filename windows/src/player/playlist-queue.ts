// Источник принадлежит вхождению очереди. Символ не уходит в карточку каталога, API, лайки и общий ref.
import type { ListTrack, Playlist, Track } from '../lib/api'
import { FREE_ROWS } from '../lib/playlist-access'

const origin = Symbol('playlist entry')
type Origin = { playlist: string; item: string; original: string }
type Row = { ref: string; [origin]?: Origin }
export type SavedOrigin = [index: number, ref: string, playlist: string, item: string, original?: string]

export const sourceOf = (row: Row | null | undefined) => row?.[origin]
export const ownList = (context: string | null) => /^(?:party:)?playlist:(pl_.+)$/.exec(context ?? '')?.[1]

export function playlistRow(row: Track, playlist?: string, item = (row as Partial<ListTrack>).item_id ?? '', original = row.ref): Track {
  if (!playlist?.startsWith('pl_')) return row
  const copy = { ...row, item_id: item, [origin]: { playlist, item, original } }
  return copy
}

export function playlistRows(rows: Track[], id?: string) {
  return id ? rows.map(row => playlistRow(row, id)) : rows
}

export function saveOrigins(rows: readonly Row[]): SavedOrigin[] {
  const result: SavedOrigin[] = []
  rows.forEach((row, i) => {
    const source = sourceOf(row)
    if (!source) return
    const saved: SavedOrigin = [i, row.ref, source.playlist, source.item]
    if (source.original !== row.ref) saved.push(source.original)
    result.push(saved)
  })
  return result
}

export function validOrigins(data: unknown, rows: readonly Row[]): data is SavedOrigin[] {
  if (!Array.isArray(data) || data.length > rows.length) return false
  const seen = new Set<number>()
  for (const x of data) {
    if (!Array.isArray(x) || (x.length !== 4 && x.length !== 5)) return false
    if (x.length === 5 && (typeof x[4] !== 'string' || !x[4])) return false
    const [index, ref, playlist, item] = x
    if (!Number.isSafeInteger(index) || !rows[index] || rows[index].ref !== ref || seen.has(index) ||
      typeof playlist !== 'string' || !playlist.startsWith('pl_') || typeof item !== 'string') return false
    seen.add(index)
  }
  return true
}

/** До v2 с источниками собственные строки известны только по контексту. Вручную добавленные и автоплей независимы. */
export function restoreOrigins(tracks: Track[], context: string | null, saved: SavedOrigin[] | undefined,
                               manual: ReadonlySet<number>, auto: ReadonlySet<number>) {
  const bound = new Map(saved?.map(([i, ref, playlist, item, original]) => [i, { playlist, item, original: original ?? ref }]))
  const legacy = saved ? undefined : ownList(context)
  return tracks.map((row, i) => {
    const source = bound.get(i)
    if (source) return playlistRow(row, source.playlist, source.item, source.original)
    return legacy && !manual.has(i) && !auto.has(i) ? playlistRow(row, legacy) : row
  })
}

/** У прежнего протокола нет ID отдельных вхождений. Проверяем всё окно, включая
 *  соседей, в исходном порядке. Второе совпадение в закрытом хвосте тоже неоднозначно. */
export function uniqueWindow(refs: readonly string[], list: Playlist): number | null {
  const source = list.tracks
  if (!source || refs.length < 2 || source.length < refs.length || source.some(t => !t.item_id) ||
    new Set(source.map(t => t.item_id)).size !== source.length) return null
  let found: number | null = null
  for (let i = 0; i <= source.length - refs.length; i++) {
    if (source[i].ref !== refs[0] || !refs.every((ref, k) => source[i + k].ref === ref)) continue
    if (found !== null) return null
    found = i
  }
  return found
}

export function bindLegacySegment(rows: Track[], list: Playlist) {
  const segment = rows.filter(row => sourceOf(row)?.playlist === list.id)
  if (segment.some(row => sourceOf(row)?.item)) return
  const start = uniqueWindow(segment.map(row => row.ref), list)
  if (start === null) return
  segment.forEach((row, i) => {
    const key = list.tracks![start + i].item_id
    const binding = sourceOf(row)!
    binding.item = key
    Object.assign(row, { item_id: key })
  })
}

export class PlaylistRank {
  private allowed = new Map<string, string>()
  private shared: boolean

  constructor(list: Playlist) {
    this.shared = !!list.owner || list.collaborators.length > 0
    for (const [i, row] of (list.tracks ?? []).entries()) {
      if (i < FREE_ROWS) this.allowed.set(row.item_id, row.ref)
    }
  }

  permits(item: string, ref: string) {
    return this.shared || (!!item && this.allowed.get(item) === ref)
  }
}

export interface QueueSlice {
  tracks: Track[]
  order: number[]
  pos: number
  entryIds: number[]
  manualIndices: Set<number>
  autoIndices: Set<number>
}

function subset(q: QueueSlice, indices: number[], order: number[], current: number): QueueSlice {
  const remap = new Map(indices.map((i, k) => [i, k]))
  const mark = (set: Set<number>) => new Set(indices.flatMap((i, k) => set.has(i) ? [k] : []))
  return {
    tracks: indices.map(i => q.tracks[i]), entryIds: indices.map(i => q.entryIds[i]),
    order: order.map(i => remap.get(i)!), pos: Math.max(0, order.indexOf(current)),
    manualIndices: mark(q.manualIndices), autoIndices: mark(q.autoIndices),
  }
}

/** Возвращаем временно скрытые записи перед прежним соседом. Правки видимой очереди остаются в силе. */
function insertHidden(before: number[], visible: number[], hidden: Set<number>) {
  const active = new Set(visible)
  const prior = new Map<number, number[]>()
  let next = -1
  for (let i = before.length - 1; i >= 0; i--) {
    const id = before[i]
    if (active.has(id)) next = id
    else if (hidden.has(id)) {
      if (!prior.has(next)) prior.set(next, [])
      prior.get(next)!.push(id)
    }
  }
  return [...visible.flatMap(id => [...(prior.get(id)?.reverse() ?? []), id]), ...(prior.get(-1)?.reverse() ?? [])]
}

export class PlaylistProjection {
  private hidden = new Set<number>()
  private prior: QueueSlice | null = null

  reset() { this.hidden.clear(); this.prior = null }

  complete(q: QueueSlice): QueueSlice {
    const old = this.prior
    if (!old) return q
    const active = new Map(q.entryIds.map((id, i) => [id, i]))
    const ids = insertHidden(old.entryIds, q.entryIds, this.hidden)
    const order = insertHidden(old.order.map(i => old.entryIds[i]), q.order.map(i => q.entryIds[i]), this.hidden)
    const index = new Map(ids.map((id, i) => [id, i]))
    const oldIndex = new Map(old.entryIds.map((id, i) => [id, i]))
    const current = q.entryIds[q.order[q.pos]] ?? old.entryIds[old.order[old.pos]]
    const manualIndices = new Set<number>(), autoIndices = new Set<number>()
    const tracks = ids.map((id, k) => {
      const source = active.has(id) ? q : old
      const i = active.get(id) ?? oldIndex.get(id)!
      if (source.manualIndices.has(i)) manualIndices.add(k)
      if (source.autoIndices.has(i)) autoIndices.add(k)
      return source.tracks[i]
    })
    return { tracks, entryIds: ids, manualIndices, autoIndices, order: order.map(id => index.get(id)!), pos: Math.max(0, order.indexOf(current)) }
  }

  apply(q: QueueSlice, allows: (row: Track) => boolean, playing: boolean) {
    const full = this.complete(q)
    const current = full.order[full.pos]
    const visible = full.tracks.map((row, i) => (playing && i === current) || allows(row))
    this.reset()
    if (visible.every(Boolean)) return full
    this.prior = full
    full.entryIds.forEach((id, i) => { if (!visible[i]) this.hidden.add(id) })
    const indices = full.tracks.flatMap((_, i) => visible[i] ? [i] : [])
    const order = full.order.filter(i => visible[i])
    const nearest = full.order.slice(full.pos).find(i => visible[i]) ?? order.at(-1) ?? -1
    return subset(full, indices, order, nearest)
  }
}
