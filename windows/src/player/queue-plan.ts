import type { Track } from '../lib/api'
import { albumNumber } from './continue-context'

export type Placement = 'next' | 'album' | 'manual'

interface Plan {
  tracks: readonly Track[]
  pos: number
  firstEditable: number
  context: string | null
  manualIndices: ReadonlySet<number>
  autoIndices: ReadonlySet<number>
}

/** Позиция в видимом порядке, без переносимой строки. Ищем в текущем
 * проходе: при повторе всего списка вставляем до разворота на первую. */
export function plannedSlot(q: Plan, order: readonly number[], placement: Placement): number | null {
  const first = Math.min(q.firstEditable, order.length)
  if (placement === 'next') return first
  if (placement === 'manual') {
    for (let p = order.length - 1; p > q.pos; p--) {
      if (q.manualIndices.has(order[p])) return Math.max(first, p + 1)
    }
    return null
  }

  const now = q.tracks[order[q.pos]]
  if (!now) return null
  const album = now.album?.ref
  const fromAlbum = !!albumNumber(now, q.context)
  if (!album && !fromAlbum) return null
  let at = first
  for (let p = q.pos + 1; p < order.length; p++) {
    const i = order[p], row = q.tracks[i]
    if (q.manualIndices.has(i)) continue // вставка между песнями не обрывает альбом
    if (q.autoIndices.has(i) || !((album && row.album?.ref === album) || (fromAlbum && albumNumber(row, q.context)))) break
    at = Math.max(first, p + 1)
  }
  return at
}
