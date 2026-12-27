import { expect, it } from 'vitest'
import { editTail, undoTail, type EditRow } from './queue-edit'
import type { Track } from '../lib/api'

function row(id: number): EditRow {
  return { id, track: { ref: 'sc:' + (id % 3), available: true } as Track, manual: id === 2, auto: id === 5 }
}
const rows = [1, 2, 3, 4, 5].map(row)
const ids = (list: EditRow[] | null) => list?.map(r => r.id)
const ok = () => true

it('переносит выделенные в порядке очереди, независимо от порядка кликов и совпадений ref', () => {
  const edit = editTail(0, rows, new Set([4, 1]), { target: 3, after: true })!
  expect(ids(edit.result)).toEqual([2, 3, 1, 4, 5])
  const restored = undoTail(edit, [0, 2], edit.result.slice(1), ok)
  expect(ids(restored)).toEqual([1, 3, 4, 5])
  expect(restored?.at(-1)?.auto).toBe(true)
})

it('не воспроизводит заново завершённый трек и не удаляет новую вставку после очистки', () => {
  const edit = editTail(0, rows, new Set(rows.map(r => r.id)), 'remove')!
  expect(edit.result).toEqual([])
  expect(ids(undoTail(edit, [0, 6], [row(7)], track => track.ref !== 'sc:1'))).toEqual([2, 3, 5, 7])
  expect(undoTail(edit, [10], [], ok)).toBeNull()
})

it('восстанавливает только удалённые этим действием позиции и их происхождение', () => {
  const edit = editTail(0, rows, new Set([2, 4]), 'remove')!
  const restored = undoTail(edit, [0, 1], [row(8), row(5)], ok)
  expect(ids(restored)).toEqual([2, 4, 8, 5])
  expect(restored?.[0].manual).toBe(true)
  expect(undoTail(edit, [0, 1, 2], [row(5)], () => false)).toEqual([row(5)])
})

it('отклоняет устаревшие позиции и перенос на самого себя', () => {
  expect(editTail(0, rows, new Set([1, 8]), 'first')).toBeNull()
  expect(editTail(0, rows, new Set([1, 2]), { target: 1, after: false })).toBeNull()
  expect(editTail(0, rows, new Set([4, 5]), 'last')).toBeNull()
})
