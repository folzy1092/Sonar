// Таймер сна в комнате: пауза только на этом устройстве, иначе комната через секунду включит музыку обратно.
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { roomContext } from '../lib/rooms/room-context'
import { player } from './player.svelte'
import { sleep } from './sleep.svelte'

const context = player.context, hook = player.roomCommandHook
beforeEach(() => { vi.useFakeTimers() })
afterEach(() => {
  sleep.cancel()
  player.context = context; player.roomCommandHook = hook
  vi.useRealTimers(); vi.restoreAllMocks()
})

it('в комнате сообщает о личной остановке, а не ставит на паузу всех', () => {
  const room = vi.fn()
  const pause = vi.spyOn(player, 'pause').mockImplementation(() => {})
  player.context = roomContext('r1'); player.roomCommandHook = room
  sleep.start(5)
  vi.advanceTimersByTime(5 * 60_000)
  expect(room.mock.calls).toEqual([[roomContext('r1'), 'pause-here']])
  expect(pause).toHaveBeenCalledOnce()
})

it('вне комнаты — обычная пауза', () => {
  const room = vi.fn()
  const pause = vi.spyOn(player, 'pause').mockImplementation(() => {})
  player.context = 'playlist:1'; player.roomCommandHook = room
  sleep.start(5)
  vi.advanceTimersByTime(5 * 60_000)
  expect(room).not.toHaveBeenCalled()
  expect(pause).toHaveBeenCalledOnce()
})
