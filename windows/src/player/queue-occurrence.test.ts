import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import type { Track } from '../lib/api'
import { player } from './player.svelte'
import { queueView } from './queue-view'

const view = () => queueView({ tracks: player.tracks, order: player.order, pos: player.pos,
  ids: player.entryIds, autoRefs: player.autoRefs })
const load = () => vi.spyOn(player as unknown as { load(play: boolean): Promise<void> }, 'load').mockResolvedValue()

beforeEach(() => {
  player.tracks = ['a', 'b', 'a', 'c', 'a', 'd'].map(ref => ({ ref, available: true } as Track))
  player.entryIds = [101, 102, 103, 104, 105, 106]
  player.order = [0, 1, 2, 3, 4, 5]
  player.pos = 2
  player.context = 'favorites'
  vi.spyOn(player as unknown as { saveState(): void }, 'saveState').mockImplementation(() => {})
})
afterEach(() => { vi.restoreAllMocks() })

it('Ранее открывает точный дубль текущего трека и сохраняет хвост', async () => {
  const decoder = load()
  const earlier = view().earlier[0]
  expect(earlier.track.ref).toBe(player.current?.ref)
  await player.playPos(earlier.pos, earlier.id)
  expect(view().current?.id).toBe(101)
  expect(view().own.map(row => row.id)).toEqual([102, 103, 104, 105, 106])
  expect(decoder).toHaveBeenCalledExactlyOnceWith(true)
})

it('после перемешивания старая строка не запускает соседний трек', async () => {
  const decoder = load()
  const earlier = view().earlier[0]
  player.order = [1, 0, 2, 4, 3, 5]
  await player.playPos(earlier.pos, earlier.id)
  expect(decoder).not.toHaveBeenCalled()
  expect(view().current?.id).toBe(103)
})

it('меню после сдвига очереди не удаляет другую запись', () => {
  const selected = view().own[1]
  player.removeUpcoming(0)
  player.removeUpcomingEntry(selected.id)
  expect(player.entryIds).toContain(106)
  expect(player.entryIds).not.toContain(105)
})

it('повторное действие из старого меню не удаляет соседнюю запись', () => {
  const selected = view().own[1]
  player.removeUpcoming(1)
  player.removeUpcomingEntry(selected.id)
  expect(view().own.map(row => row.id)).toEqual([104, 106])
})
