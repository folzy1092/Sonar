import { describe, expect, it } from 'vitest'
import { admittedSlots, anchorFits, gapOrder, rankInOrder } from './set-builder-slots'
import { buildSet, type SetInput } from './set-builder'
import { timeSet } from './set-builder-time'
import { BLEND_DEFAULTS } from './controller.svelte'

const input = Array.from({ length: 13 }, (_, i): SetInput => ({ ref: String(i), bpm: 120, key: 0, loudness: -9 }))
const order = input.map(t => t.ref)

describe('G03 · отдельные места одного сета', () => {
  it('удерживает четыре точных позиции и состав каждого из трёх промежутков', () => {
    const locked = new Set(['0', '4', '8', '12'])
    const next = gapOrder(input, order, locked, 'wave', true)
    expect(anchorFits(order, next, locked)).toBe(true)
    for (const i of [1,5,9]) {
      const group = next.slice(i, i + 3)
      expect(group).not.toEqual(order.slice(i, i + 3))
      expect(group.slice().sort()).toEqual(order.slice(i, i + 3).sort())
    }
    expect(order).toEqual(input.map(t => t.ref))
  })

  it('проверяет ранг каждого выбранного вхождения, даже когда у всех один ref', () => {
    const saved = Array.from({ length: 2000 }, (_, i) => ({ ref: 'sc:1', item_id:'row' + (i + 1) }))
    const picked = [saved[500], saved[499], saved[0]]
    expect(admittedSlots(picked, saved)).toEqual([saved[499], saved[0]])
    expect(admittedSlots(picked, saved.slice(1))).toEqual([saved[500], saved[499]])
    expect(admittedSlots(picked, saved.filter((_, i) => i !== 999))).toEqual([saved[499], saved[0]])
    expect(admittedSlots([{ref:'sc:2', item_id:'row1'}, {ref:'sc:1'}], saved)).toEqual([])
  })

  it('при смене длины позицию нельзя неявно перенести или выбросить', () => {
    const locked = new Set(['2','8'])
    expect(anchorFits(order, order.slice(0,9), locked)).toBe(true)
    expect(anchorFits(order, order.slice(0,8), locked)).toBe(false)
    expect(anchorFits(order, order.slice(1), locked)).toBe(false)
    expect(anchorFits(order, order.slice().reverse(), locked)).toBe(false)
  })

  it('смешанные данные сохраняют старый порядок G04 без закреплений и не шевелят хвост без анализа', () => {
    const tracks = input.map((row,i) => i > 9 ? { ...row, bpm:null } : { ...row, bpm:100 + i, key:(i*7)%24 })
    expect(gapOrder(tracks, order, new Set(), 'fall', false)).toEqual(buildSet(tracks,'fall').rows.map(r=>r.ref))
    const shuffled = gapOrder(tracks, order, new Set(['9']), 'wave', true)
    expect(shuffled.slice(-4)).toEqual(['9','10','11','12'])
    expect(gapOrder(tracks, order, new Set(order), 'rise', true)).toEqual(order)
  })

  it('после перестановки заново считает границы по обе стороны закреплённой строки', () => {
    const rows = input.map((r,i)=>i === 5 ? {...r, bpm:159} : r)
    const result = rankInOrder(rows, order)
    expect(result.jumps).toBe(2)
    expect(result.rows.filter(r=>r.jump).map(r=>r.ref)).toEqual(['5','6'])
  })

  it('G01 считает длительность в порядке закреплений, включая скорость первого вхождения', async () => {
    const tracks = order.map(ref=>({ ref, durationMs:180_000, rate:ref==='6' ? 2 : 1, linked:true, analysis:null }))
    const wanted = ['6','9','0','2','3','4','7','11']
    const result = await timeSet(tracks,'wave',20,{ settings:BLEND_DEFAULTS, crossfadeMs:6000, order:wanted })
    expect(result.rows.map(r=>r.ref)).toEqual(wanted.slice(0,7))
    expect(result.durationMs).toBe(1_134_000)
  })
})
