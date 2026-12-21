import { expect, it } from 'vitest'
import vectors from '../../../shared/playlist-access-v1.json'
import { playlistAccess, playlistQueue, type CollectionMode } from './playlist-access'

const ids = (n: number) => Array.from({ length: n }, (_, i) => String(i + 1))

it('Q1/Q5: compares occurrence IDs and space after removals', () => {
  expect(vectors.version).toBe(1)
  for (const test of vectors.cases) {
    const order = ids(test.size).filter((id) => !test.remove?.includes(Number(id)))
    const gate = playlistAccess(order, test.tier as CollectionMode)
    expect([gate.playable, gate.space]).toEqual([test.playable, test.space])
    expect(order.filter(gate.allows)).toEqual(order.slice(0, test.playable))
    if (test.promoted) expect(order.filter(gate.allows).map(Number).filter((n) => n > 500)).toEqual(test.promoted)
  }
})

it('Q4: preserves duplicates by ID, finds the tapped row after filtering and stops at 500', () => {
  const order = ids(2000)
  const rows = order.map((item_id) => ({ item_id, ref: item_id === '501' ? 'sc:50' : 'sc:' + item_id }))
  const gate = playlistAccess(order, 'free')
  const queue = playlistQueue(gate, rows, '499')!
  expect(queue.tracks.slice(queue.index)).toEqual(rows.slice(498, 500))
  expect(playlistQueue(gate, rows, '501')).toBeNull()
  expect(playlistQueue(gate, [rows[500], rows[899]])).toBeNull()
  expect(playlistQueue(gate, rows.toReversed(), '500')?.index).toBe(0)
  expect(playlistQueue(gate, rows.toReversed())?.tracks).toContain(rows[49])
  expect(playlistQueue(gate, [...rows.slice(0, 30), ...rows.slice(500, 512)])?.tracks).toHaveLength(30)
  expect(playlistQueue(playlistAccess(['501'], 'free'), [rows[500]])?.tracks).toEqual([rows[500]])
  for (const mode of ['deep', 'free', 'deep', 'off'] as const) {
    expect(playlistQueue(playlistAccess(order, mode), rows)?.tracks.length).toBe(mode === 'free' ? 500 : 2000)
  }
  expect(order).toEqual(ids(2000))
  const moved = playlistAccess(['501', ...order.filter((id) => id !== '501')], 'free')
  expect(moved.allows('501')).toBe(true)
  expect(moved.allows('500')).toBe(false)
  expect(gate.allows('501')).toBe(false)
})
