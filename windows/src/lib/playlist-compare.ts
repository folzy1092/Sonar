// Первым всегда идёт список, из которого открыли сравнение. Берём его сохранённый
// порядок. Поиск, временная сортировка и офлайн-фильтр страницы сюда не попадают.
import type { ListTrack } from './api'
import { FREE_ROWS } from './playlist-access'

export interface CompareSource {
  id: string
  name: string
  tracks: readonly ListTrack[]
}

export type Comparison = [CompareSource, CompareSource]
export type Selection = 'common' | 'first' | 'second' | 'both'

/** Как и в сборщике сета, только при действующем ограничении Free. */
export { FREE_ROWS }

export function compareLists([a, b]: Comparison, repeats: boolean, limited: boolean) {
  const take = (list: CompareSource) => limited && list.id !== 'favorites'
    ? list.tracks.slice(0, FREE_ROWS) : list.tracks
  const first = take(a)
  const second = take(b)
  const excluded = a.tracks.length + b.tracks.length - first.length - second.length
  const left = new Set(first.map(t => t.ref))
  const right = new Set(second.map(t => t.ref))
  const seen = new Set<string>()
  const rows: Record<Selection, ListTrack[]> = { common: [], first: [], second: [], both: [] }
  for (const track of first) {
    if (!repeats && seen.has(track.ref)) continue
    seen.add(track.ref)
    rows.both.push(track)
    rows[right.has(track.ref) ? 'common' : 'first'].push(track)
  }
  // Для общих версий берём вхождения из первого плейлиста.
  // «Оба» с повторами сохраняет каждое вхождение из обоих списков.
  for (const track of second) {
    if (!repeats && seen.has(track.ref)) continue
    seen.add(track.ref)
    rows.both.push(track)
    if (!left.has(track.ref)) rows.second.push(track)
  }
  return { rows, excluded }
}

/** Не переносим устаревшие данные карточки в общий кэш при сохранении. */
export function sameComparison(before: Comparison, after: Comparison): boolean {
  return before.every((source, index) => {
    const other = after[index]
    return source.id === other.id && source.name === other.name &&
      source.tracks.length === other.tracks.length && source.tracks.every((row, i) => {
        const next = other.tracks[i]
        return row.item_id === next.item_id && row.ref === next.ref && row.title === next.title &&
          row.artist === next.artist && row.available === next.available && row.duration_ms === next.duration_ms
      })
  })
}
