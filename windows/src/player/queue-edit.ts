import type { Track } from '../lib/api'

export interface EditRow {
  id: number
  track: Track
  auto: boolean
  manual: boolean
}

export type QueueChange = 'remove' | 'first' | 'last' | { target: number; after: boolean }

export interface QueueEdit {
  anchor: number
  before: EditRow[]
  deleted: Set<number>
  result: EditRow[]
}

/** Граница до первого редактируемого вхождения учитывает уже принятую вторую деку. */
export function editTail(anchor: number, before: EditRow[], selection: ReadonlySet<number>, action: QueueChange): QueueEdit | null {
  if (!selection.size) return null
  const moving = before.filter(row => selection.has(row.id))
  if (moving.length !== selection.size) return null
  const result = before.filter(row => !selection.has(row.id))
  if (action !== 'remove') {
    let at = action === 'first' ? 0 : result.length
    if (typeof action === 'object') {
      const index = result.findIndex(row => row.id === action.target)
      if (index < 0) return null
      at = index + Number(action.after)
    }
    result.splice(at, 0, ...moving)
    if (result.every((row, i) => row.id === before[i].id)) return null
  }
  return { anchor, before, result, deleted: action === 'remove' ? new Set(selection) : new Set() }
}

/** Сыгранное и обе активные деки не переставляем. Новые вставки остаются у своего следующего соседа. */
export function undoTail(edit: QueueEdit, prefix: number[], current: EditRow[], available: (track: Track) => boolean): EditRow[] | null {
  const frozen = new Set(prefix)
  if (!frozen.has(edit.anchor)) return null
  const previous = new Set(edit.before.map(row => row.id))
  const live = new Map(current.map(row => [row.id, row]))
  const insertions = new Map<number, EditRow[]>()
  let added: EditRow[] = []
  for (const row of current) {
    if (!previous.has(row.id)) added.push(row)
    else if (added.length) {
      insertions.set(row.id, added)
      added = []
    }
  }
  const result: EditRow[] = []
  for (const original of edit.before) {
    if (frozen.has(original.id)) continue
    const row = live.get(original.id)
    if (row) {
      const extra = insertions.get(row.id)
      if (extra) result.push(...extra)
      result.push(row)
    } else if (edit.deleted.has(original.id) && available(original.track)) result.push(original)
  }
  result.push(...added)
  return result
}
