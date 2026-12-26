import { expect, it } from 'vitest'
import { partyNext } from './party-next'
import { PartyOrder } from './party-core'

const rows = (s: string) => [...s].map(ref => ({ ref }))
function next(source: string, group: string, manual: number[] = [], accepted = false, auto: number[] = []) {
  const tracks = rows(source)
  const { order, marked, added } = partyNext(tracks, tracks.map((_,i) => i), 0, new Set(manual), new Set(auto), rows(group), accepted)
  const all = [...tracks, ...added]
  expect(order.slice().sort((a,b) => a-b)).toEqual(all.map((_, i) => i))
  return { order, refs: order.map(i => all[i].ref).join(''), manual: [...marked] }
}
it('G06 · ставит ручную группу перед свободными местами и сохраняет ключи очереди', () => {
  expect(next('ABCD', 'XDC')).toEqual({ order:[0,4,3,2,1], refs:'AXDCB', manual:[4,3,2] })
  expect(next('ABCD', 'B')).toEqual({ order:[0,1,2,3], refs:'ABCD', manual:[1] })
  expect(next('ABCD', 'B', [1])).toEqual({ order:[0,4,1,2,3], refs:'ABBCD', manual:[1,4] })
  expect(next('ABCD', 'D', [], false, [3]).refs).toBe('ADBCD')
})
it('G06 · не отменяет принятую B и не удваивает её по первой команде', () => {
  expect(next('ABCD', 'B', [], true)).toEqual({ order:[0,1,2,3], refs:'ABCD', manual:[1] })
  expect(next('ABCD', 'BX', [], true).refs).toBe('ABXCD')
  expect(next('ABCD', 'X', [], true).refs).toBe('ABXCD')
  expect(next('ABCD', 'BB', [], true).refs).toBe('ABBCD')
})
it('G06 · сохраняет повторы в источнике и в точном ручном запросе', () => {
  expect(next('ABCB', 'BB').order).toEqual([0,1,3,2])
  expect(next('ABCD', 'BB').order).toEqual([0,1,4,2,3])
  expect(next('ABBC', 'BB', [1]).order).toEqual([0,2,4,1,3])
})
it('G06 · 2000 мест, в том числе несмежные ручные повторы, без потери идентификаторов', () => {
  const s = 'ABCD'.repeat(500)
  const n = next(s, 'BCD'.repeat(500), [1,3,8,200])
  expect(n.order).toHaveLength(2002)
  expect(n.refs.startsWith('A'+'BCD'.repeat(500))).toBe(true)
})
it('G06 · вычёркивает удалённые и из текущих кандидатов, и из остатка', () => {
  const ids = Array.from({length:30}, (_,i) => String(i))
  const o = new PartyOrder(ids, () => .5, '0')
  expect(o.first).toBe('0')
  o.retain(new Set(['1','29']))
  o.refill(() => false)
  expect(o.pool.slice().sort()).toEqual(['1','29'])
  o.retain(new Set())
  expect(o.done).toBe(true)
})
