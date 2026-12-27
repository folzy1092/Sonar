import type { Playlist, Track } from '../lib/api'
import { ownList, PlaylistRank, sourceOf } from './playlist-queue'

// Номер берётся при открытии альбома до фильтра офлайна, shuffle и перестановок.
// В карточку каталога и сетевые запросы это поле не попадает.
const albumSlot = Symbol('album slot')
type AlbumRow = Track & { [albumSlot]?: { context: string; ref: string; number: number } }

export function albumRow(row: Track, context: string, number: number): AlbumRow {
  return { ...row, [albumSlot]: { context, ref: row.ref, number } }
}

export function albumNumber(row: AlbumRow, context: string | null) {
  const slot = row[albumSlot]
  return slot && slot.context === context && slot.ref === row.ref ? slot.number : 0
}

export function continueDetails(row: Track, context: string, title: string | null, list: Playlist | null, limited: boolean) {
  if (!row.available) return null
  if (context.startsWith('album:')) {
    const number = albumNumber(row, context)
    return number && title?.trim() ? { title, number } : null
  }
  const id = ownList(context), origin = sourceOf(row)
  if (!id || !context.startsWith('playlist:') || list?.id !== id || list.hidden || !list.tracks || !list.name.trim() ||
      origin?.playlist !== id || !origin.item || origin.original !== row.ref) return null
  const index = list.tracks.findIndex(item => item.item_id === origin.item)
  const item = list.tracks[index]
  if (!item?.available || item.ref !== origin.original ||
      limited && !new PlaylistRank(list).permits(origin.item, origin.original)) return null
  return { title: list.name, number: index + 1 }
}
