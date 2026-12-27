import { describe, expect, it } from 'vitest'
import { albumRow } from './continue-context'
import { plannedSlot } from './queue-plan'
import { nextPos } from './queue'
import type { Track } from '../lib/api'

const song = (ref: string, album?: string) => ({ ref, album: album ? { ref: album } : null } as Track)
const input = () => ({
  tracks: [song('a', '1'), song('a', '1'), song('manual'), song('b', '1'), song('c', '2'), song('d', '1')],
  firstEditable: 1, pos: 0, context: null as null | string,
  manualIndices: new Set([2]), autoIndices: new Set<number>(),
})
describe('J05 · границы вставки в текущем проходе', () => {
  it('считает по вхождениям и порядку, пропускает ручную вставку между песнями альбома', () => {
    const q = input(), order = [1, 2, 0, 3, 4, 5]
    expect(plannedSlot(q, order, 'album')).toBe(4)
    expect(plannedSlot(q, order, 'manual')).toBe(2)
    q.autoIndices.add(3)
    expect(plannedSlot(q, order, 'album')).toBe(3)
  })
  it('при повторе вставляет до разворота, повтор одной песни не снимает', () => {
    const q = { ...input(), pos: 4, firstEditable: 5 }
    const order = [5, 4, 3, 2, 0, 1]
    const at = plannedSlot(q, order, 'album')
    expect(at).toBe(6)
    expect(nextPos(5, 7, 'all', false)).toBe(at)
    expect(nextPos(5, 7, 'one', false)).toBe(5)
    expect(nextPos(5, 7, 'one', true)).toBe(at)
    expect(nextPos(6, 7, 'all', false)).toBe(0)
    expect(plannedSlot(q, order, 'manual')).toBeNull()
  })
  it('сохраняет вторую принятую деку и распознаёт треки альбома без заполненного album', () => {
    const q = input(), context = 'album:demo'
    q.context = context
    q.firstEditable = 2
    q.tracks = [albumRow(song('x'), context, 1), albumRow(song('y'), context, 2), song('z')]
    expect(plannedSlot(q, [0,1,2], 'next')).toBe(2)
    expect(plannedSlot(q, [0,1,2], 'album')).toBe(2)
  })
})
