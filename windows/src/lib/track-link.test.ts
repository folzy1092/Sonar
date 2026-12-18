import { expect, it, vi } from 'vitest'
import { trackOpener } from './track-link'

it('opens only the exact, latest available track, without queue changes on errors', async () => {
  type T = { ref: string; available: boolean }
  let finish!: (t: T) => void
  const slow = new Promise<T>(res => { finish = res })
  const find = vi.fn(async (ref: string) => ref === 'sc:1' ? slow : { ref: 'ym:2', available: true })
  const open = vi.fn(), fail = vi.fn(), handle = trackOpener(find, open, fail, () => null)
  const first = handle('sc:1')
  await handle('ym:2')
  finish({ ref: 'sc:1', available: true })
  await first
  expect(open.mock.calls).toEqual([[{ ref: 'ym:2', available: true }]])
  await handle('sc:9')
  await handle('local:1')
  expect(fail).toHaveBeenCalledTimes(1)
  expect(find).toHaveBeenCalledTimes(3)
  expect(open).toHaveBeenCalledTimes(1)
})
