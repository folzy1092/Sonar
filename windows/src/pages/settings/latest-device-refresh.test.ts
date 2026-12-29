import { expect, it, vi } from 'vitest'
import { latestDeviceRefresh } from './latest-device-refresh'

function deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (reason: unknown) => void
  const promise = new Promise<T>((res, rej) => { resolve = res; reject = rej })
  return { promise, resolve, reject }
}

it('keeps new hotplug result when older query finishes later', async () => {
  const first = deferred<string[]>(), second = deferred<string[]>()
  const apply = vi.fn()
  const load = vi.fn().mockReturnValueOnce(first.promise).mockReturnValueOnce(second.promise)
  const refresh = latestDeviceRefresh(load, apply)
  const a = refresh.refresh(), b = refresh.refresh()
  second.resolve(['new'])
  await b
  first.resolve(['old'])
  await a
  expect(apply).toHaveBeenCalledExactlyOnceWith(['new'])
})

it('closing/reopening invalidates old request; a failed refresh preserves the existing list', async () => {
  const old = deferred<string[]>(), next = deferred<string[]>(), failed = deferred<string[]>()
  const apply = vi.fn()
  const load = vi.fn().mockReturnValueOnce(old.promise).mockReturnValueOnce(next.promise).mockReturnValueOnce(failed.promise)
  const refresh = latestDeviceRefresh(load, apply)
  const a = refresh.refresh()
  refresh.invalidate()
  const b = refresh.refresh()
  next.resolve(['reopened'])
  await b
  old.resolve(['closed'])
  await a
  const c = refresh.refresh()
  failed.reject(new Error('unavailable'))
  await c
  expect(apply).toHaveBeenCalledExactlyOnceWith(['reopened'])
})
