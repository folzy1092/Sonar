import { expect, it, vi } from 'vitest'
import { sharedLinkDrain, sharedLinkOpener, trackOpener } from './track-link'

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
  expect(open.mock.calls.map(args => args[0])).toEqual([{ ref: 'ym:2', available: true }])
  await handle('sc:9')
  await handle('local:1')
  expect(fail).toHaveBeenCalledTimes(1)
  expect(find).toHaveBeenCalledTimes(3)
  expect(open).toHaveBeenCalledTimes(1)
})

it('rechecks availability after an asynchronous lookup: an offline switch cannot navigate to the previous record', async () => {
  let offline = false
  const fail = vi.fn(), open = vi.fn()
  const resolve = vi.fn(async (ref: string) => { offline = true; return { ref, available: true } })
  const link = trackOpener(resolve, open, fail, () => 'signed-in', () => !offline)
  await link('sc:123')
  expect(open).not.toHaveBeenCalled()
  expect(fail).toHaveBeenCalledOnce()
})

function gate<T>() {
  let resolve!: (value: T) => void
  return { promise: new Promise<T>(res => { resolve = res }), resolve }
}

it.each([[false, true], [true, true], [false, false], [true, false]])(
  'serializes decoder/rollback: A=%s, B=%s; a stale install cannot discard the accepted successor',
  async (okA, okB) => {
    const installedA = gate<void>(), installedB = gate<void>(), a = gate<boolean>(), b = gate<boolean>()
    let queue = 'prior', userIntent = 4
    const snapshots: string[] = [], shown: string[] = []
    const link = trackOpener(async ref => ({ ref, available: true }), async (track, latest) => {
      const was = queue
      snapshots.push(was)
      queue = track.ref
      const first = track.ref === 'sc:1'
      ;(first ? installedA : installedB).resolve()
      const ready = await (first ? a : b).promise
      if (ready && latest()) shown.push(track.ref)
      else queue = was // a rollback is internal, not a new intention
    }, () => {}, () => String(userIntent))
    const A = link('sc:1'); await installedA.promise
    const B = link('sc:2'); a.resolve(okA); await installedB.promise; b.resolve(okB)
    await Promise.all([A, B])
    expect(snapshots).toEqual(['prior', 'prior'])
    expect(queue).toBe(okB ? 'sc:2' : 'prior')
    expect(shown).toEqual(okB ? ['sc:2'] : [])
    expect(userIntent).toBe(4)
  },
)


it('a malformed playlist is ignored, a valid one cancels the exact pending track without opening it', async () => {
  const pending = gate<{ ref: string; available: boolean }>()
  const find = vi.fn(() => pending.promise), open = vi.fn(), fail = vi.fn(), playlist = vi.fn()
  const shared = sharedLinkOpener(trackOpener(find, open, fail, () => null), playlist)
  const first = shared({ kind: 'track', ref: 'sc:41' })
  for (const code of ['abcdef', 'abcdefgh', 'abcdef\n', 'abcdefg?x=1', 'abcдefg', null]) {
    await shared({ kind: 'playlist', code })
  }
  expect(playlist).not.toHaveBeenCalled()
  await shared({ kind: 'playlist', code: 'aBcDE90' })
  expect(playlist).toHaveBeenCalledExactlyOnceWith('aBcDE90')
  pending.resolve({ ref: 'sc:41', available: true })
  await first
  expect(open).not.toHaveBeenCalled()
  expect(fail).not.toHaveBeenCalled()
})


it('a queued drain from the old account cannot consume the new account’s inbox target', async () => {
  const first = gate<unknown>(), target = { kind: 'playlist', code: 'aBcDE90' }
  let owner = 'A1'
  const read = vi.fn().mockReturnValueOnce(first.promise).mockResolvedValueOnce(target).mockResolvedValue(null)
  const opened = vi.fn(async (_: unknown) => {})
  const drain = sharedLinkDrain(read, opened, () => owner)
  const inFlight = drain()
  await Promise.resolve()
  expect(read).toHaveBeenCalledOnce()
  const queuedOld = drain()
  owner = 'B1'
  const queuedNew = drain()
  first.resolve(null)
  await Promise.all([inFlight, queuedOld, queuedNew])
  expect(read).toHaveBeenCalledTimes(2)
  expect(opened).toHaveBeenCalledExactlyOnceWith(target)
})
