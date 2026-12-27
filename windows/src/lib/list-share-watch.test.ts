import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { watchListAccess } from './list-share-watch'

let hidden = false
function visibility(value: boolean) {
  hidden = value
  document.dispatchEvent(new Event('visibilitychange'))
}
beforeEach(() => {
  hidden = false
  vi.useFakeTimers()
  vi.stubGlobal('window', new EventTarget())
  vi.stubGlobal('document', Object.defineProperty(new EventTarget(), 'hidden', { get: () => hidden }))
})
afterEach(() => { vi.useRealTimers(); vi.unstubAllGlobals() })

it('R08 · старый ответ после возврата не открывает уже отозванную карточку', async () => {
  let finish!: () => void
  const check = vi.fn().mockReturnValueOnce(new Promise<void>(resolve => finish = resolve)).mockRejectedValueOnce('not_found')
  const clear = vi.fn(), conceal = vi.fn()
  const stop = watchListAccess(check, () => false, clear, conceal)
  await vi.advanceTimersByTimeAsync(60_000)
  visibility(true)
  await vi.advanceTimersByTimeAsync(180_000)
  expect(check).toHaveBeenCalledTimes(1)
  visibility(false)
  finish()
  await vi.advanceTimersByTimeAsync(0)
  expect(clear).toHaveBeenCalledWith('missing')
  expect(conceal.mock.calls).toEqual([[true]])
  stop()
  visibility(true)
  visibility(false)
  await vi.advanceTimersByTimeAsync(180_000)
  expect(check).toHaveBeenCalledTimes(2)
})

it('R08 · временный сбой на активной странице не равен отзыву, в офлайне запросов нет', async () => {
  const check = vi.fn().mockRejectedValue('network'), clear = vi.fn()
  let offline = false
  const stop = watchListAccess(check, () => offline, clear, vi.fn())
  await vi.advanceTimersByTimeAsync(60_000)
  expect(clear).not.toHaveBeenCalled()
  visibility(true)
  offline = true
  visibility(false)
  expect(clear).toHaveBeenCalledWith('offline')
  expect(check).toHaveBeenCalledTimes(1)
  stop()
})

it('R08 · сервер без HEAD не опрашивается по кругу', async () => {
  const check = vi.fn().mockRejectedValue('unsupported'), clear = vi.fn(), conceal = vi.fn()
  const stop = watchListAccess(check, () => false, clear, conceal)
  visibility(true)
  visibility(false)
  await vi.advanceTimersByTimeAsync(180_000)
  expect(check).toHaveBeenCalledTimes(1)
  expect(clear).not.toHaveBeenCalled()
  expect(conceal.mock.calls).toEqual([[true],[false]])
  stop()
})
