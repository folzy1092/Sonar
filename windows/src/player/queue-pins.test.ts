import { describe, expect, it } from 'vitest'
import type { Track } from '../lib/api'
import { buildSnapshot, parseSnapshot } from './snapshot'
import { orderWithPins, stableRank } from './queue-pins'

describe('J06 · закрепления по вхождениям', () => {
  const tracks = ['sc:123','ym:55','ym:55','sc:123','local:тест','yt:w','sc:3','sc:4'].map(ref => ({ ref }))
  it('одинаковая сортировка для повторов и UTF-8, включая копию текущего трека', () => {
    expect(stableRank('local:тест', 0)).toBe(4175759780)
    expect(stableRank('ym:55', 1)).toBe(3008458521)
    expect(orderWithPins(tracks, 1, [3,2], true)).toEqual({ order:[1,3,2,6,5,7,0,4], pos:0 })
    expect(orderWithPins(tracks, 4, [3,2], false)).toEqual({ order:[0,1,4,3,2,5,6,7], pos:2 })
  })
  it('добавление хвоста не перемешивает старые позиции между собой', () => {
    const base = orderWithPins(tracks, 4, [3,2], true)
    for (let n = 1; n < 100; n++) {
      const bigger = tracks.concat(Array.from({length:n}, (_,i) => tracks[i % 8]))
      const { order } = orderWithPins(bigger, 4, [3,2], true)
      expect(new Set(order).size).toBe(bigger.length)
      expect(order.slice(0,3)).toEqual([4,3,2])
      expect(order.filter(i => i < 8)).toEqual(base.order)
    }
  })
  it('переносит индексы окна независимо от отметок источника и переживает неверные метки', () => {
    const rows = Array.from({length:2100}, (_,i) =>
      ({ ref:'sc:1', title:String(i), artist:'A', duration_ms:123000 } as Track))
    const body = buildSnapshot({ account:'u', seq:1, savedAt:1, tracks:rows, order:rows.map((_,i) => i),
      pos:2050, positionMs:9000, shuffle:true, repeat:'off', context:null, contextTitle:null,
      autoRefs:[], autoIndices:new Set([2051]), manualIndices:new Set([2052]), pinnedIndices:new Set([2051,2052]) })
    const back = parseSnapshot(JSON.stringify(body),'u')!
    expect(back.pinned_indices).toEqual([1951,1952])
    expect(back.tracks[1951].title).toBe('2051')
    const bad = parseSnapshot(JSON.stringify({...body, pinned_indices:[-1,3,3]}),'u')!
    expect(bad.pinned_indices).toBeUndefined()
    expect(bad.manual_indices).toEqual([1952])
  })
})
