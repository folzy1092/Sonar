import { makeOrder, nextPos } from '../player/queue'
import { expect, it } from 'vitest'
import vectors from '../../../shared/playlist-access-v1.json'
import { playlistAccess, playlistQueue, playlistSnapshot, type CollectionMode } from './playlist-access'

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

it('Q4/T09: перемешивание и повтор идут только по допущенным вхождениям, даже после сортировки', () => {
  const order = ids(2000)
  const access = playlistAccess(order, 'free')
  const rows = order.map(item_id => ({ item_id }))
  for (const sorted of [rows, rows.toReversed()]) {
    const { tracks, index } = playlistQueue(access, sorted, '500')!
    for (let seed of [19, 821, 2026]) {
      const rand = () => ((seed = (Math.imul(1664525, seed) + 1013904223) >>> 0) / 2 ** 32)
      const shuffled = makeOrder(tracks.length, index, true, rand)
      const item = (pos: number) => tracks[shuffled[pos]].item_id
      expect(item(0)).toBe('500')
      expect(new Set(shuffled.map((_, i) => item(i)))).toEqual(new Set(order.slice(0, 500)))
      expect(item(nextPos(0, shuffled.length, 'one', false)!)).toBe('500')
      expect(nextPos(0, shuffled.length, 'one', true)).toBe(1)
      expect(item(nextPos(499, shuffled.length, 'all', false)!)).toBe('500')
      expect(nextPos(499, shuffled.length, 'off', false)).toBeNull()
    }
  }
})

it('T10/T12/T15/T16: checks the original occurrence at dispatch after changes of access and source', () => {
  const rows = ids(502).map(item_id => ({ item_id, ref: 'duplicate' }))
  const menu = { playlistId: 'mine', itemId: '501' }
  const deck = { ...menu, ref: 'other-service' }
  const independent = { ...deck, playlistId: 'favorites' }
  const mixed = [deck, independent, { ...menu, itemId: '500' }]
  for (const mode of ['deep', 'free', 'deep', 'off'] as const) {
    const current = playlistSnapshot('mine', rows, mode)
    expect(current.permits(menu)).toBe(mode !== 'free')
    expect(mixed.filter(current.permits)).toEqual(mode === 'free' ? mixed.slice(1) : mixed)
    expect(current.queue(rows.toReversed(), rows[500])?.tracks[1]).toEqual(mode === 'free' ? undefined : rows[500])
  }
  const updated = playlistSnapshot('mine', rows.slice(1), 'free')
  expect(updated.permits(deck)).toBe(true)
  expect(updated.permits({ ...menu, itemId: '1' })).toBe(false)
  expect(updated.permits({ playlistId: 'mine' })).toBe(false)
  expect(updated.queue([{}, rows[1]], {})).toBeNull()
  expect(updated.queue([rows[501], rows[500]], rows[500])).toEqual({ tracks: [rows[500]], index: 0 })
})
