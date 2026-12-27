import { expect, it, vi } from 'vitest'
import { LiveBindings } from './live-bindings'

const listen = vi.hoisted(() => vi.fn())
vi.mock('@tauri-apps/api/event', () => ({ listen }))

it('отключает первую подписку при отказе второй, допускает повторный вход', async () => {
  const bindings = new LiveBindings()
  const event = vi.fn(), state = vi.fn(), off = vi.fn()
  listen.mockResolvedValueOnce(off).mockRejectedValueOnce(new Error('closed')).mockResolvedValue(off)
  expect(await bindings.start(event, state)).toBeUndefined()
  expect(off).toHaveBeenCalledOnce()
  const current = await bindings.start(event, state)
  expect(current?.()).toBe(true)
  const old = listen.mock.calls.slice(-2)
  bindings.stop()
  expect(off).toHaveBeenCalledTimes(3)
  await bindings.start(event, state)
  expect(current?.()).toBe(false)
  old.forEach(([, callback]) => callback({payload: true}))
  expect(event).not.toHaveBeenCalled()
  expect(state).not.toHaveBeenCalled()
  listen.mock.calls.at(-1)![1]({payload: true})
  expect(state).toHaveBeenCalledOnce()
  bindings.stop()
})

it('не оставляет обработчик, если окно закрылось до ответа live-state', async () => {
  const bindings = new LiveBindings()
  const off = vi.fn()
  listen.mockResolvedValueOnce(off).mockImplementationOnce(async () => {
    bindings.stop()
    return off
  })
  const current = await bindings.start(vi.fn(), vi.fn())
  expect(current?.()).toBe(false)
  expect(off).toHaveBeenCalledTimes(2)
})
