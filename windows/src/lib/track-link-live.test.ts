import { beforeEach, expect, it, vi } from 'vitest'
import { invalidateImportScope } from './import-scope'
import { openMoment, watchSharedLinks } from './track-link-live'

const io = vi.hoisted(() => ({
  invoke: vi.fn(), listen: vi.fn(), go: vi.fn(), cached: vi.fn(), fill: vi.fn(), stream: vi.fn(),
  play: vi.fn(), playShared: vi.fn(), menu: vi.fn(), toast: vi.fn(),
  account: { user: { id: 'A' } },
}))
vi.mock('@tauri-apps/api/core', () => ({ invoke: io.invoke }))
vi.mock('@tauri-apps/api/event', () => ({ listen: io.listen }))
vi.mock('../app/router.svelte', () => ({ router: { go: io.go } }))
vi.mock('../player/player.svelte', () => ({ player: {
  current: null, settledRef: () => false, sharedSessionProtected: false, intentGeneration: 0,
  play: io.play, playShared: io.playShared,
} }))
vi.mock('./account.svelte', () => ({ account: io.account }))
vi.mock('./api', () => ({ api: { cachedTracks: io.cached, fillTracks: io.fill, streamUrl: io.stream } }))
vi.mock('./i18n.svelte', () => ({ t: (s: string) => s }))
vi.mock('./offline.svelte', () => ({ offline: { on: false, init: async () => {}, allows: () => true } }))
vi.mock('./toast.svelte', () => ({ toast: { show: io.toast } }))
vi.mock('./menu.svelte', () => ({ trackMenu: { open: io.menu } }))

function gate<T>() {
  let resolve!: (value: T) => void
  return { promise: new Promise<T>(res => { resolve = res }), resolve }
}
const item = { ref: 'sc:12', available: true }
const playlist = { kind: 'playlist', code: 'aBcDE90' }
const track = { kind: 'track', ref: item.ref }
function warm() {
  expect(io.listen).toHaveBeenCalledWith('shared-link:ready', expect.any(Function))
  const drain = io.listen.mock.calls[0][1] as () => Promise<void>
  return drain()
}

beforeEach(() => {
  vi.resetAllMocks()
  io.account.user.id = 'A'
  io.invoke.mockResolvedValue(null)
  io.listen.mockResolvedValue(() => {})
  io.cached.mockResolvedValue([item])
  io.stream.mockResolvedValue({ ref: item.ref })
  io.playShared.mockResolvedValue(true)
})

it('cold playlist opens the existing shared view, without playing, looking up a track or saving', async () => {
  io.invoke.mockResolvedValueOnce(playlist)
  await watchSharedLinks()
  await vi.waitFor(() => expect(io.go).toHaveBeenCalledExactlyOnceWith('shared', playlist.code))
  expect(io.invoke).toHaveBeenCalledExactlyOnceWith('take_shared_link')
  expect(io.cached).not.toHaveBeenCalled()
  expect(io.playShared).not.toHaveBeenCalled()
  expect(io.play).not.toHaveBeenCalled()
  // Duplicate ready notification after the native inbox was drained.
  await warm()
  expect(io.go).toHaveBeenCalledTimes(1)
})

it('warm playlist supersedes slow track lookup; malformed playlist cannot displace the next valid track', async () => {
  const pending = gate<typeof item[]>()
  io.cached.mockReturnValueOnce(pending.promise)
  io.invoke.mockResolvedValueOnce(track)
  await watchSharedLinks()
  await vi.waitFor(() => expect(io.cached).toHaveBeenCalledOnce())
  io.invoke.mockResolvedValueOnce(playlist)
  await warm()
  expect(io.go).toHaveBeenCalledExactlyOnceWith('shared', playlist.code)
  pending.resolve([item])
  await new Promise(resolve => setTimeout(resolve, 0))
  expect(io.stream).not.toHaveBeenCalled()
  expect(io.playShared).not.toHaveBeenCalled()
  io.invoke.mockResolvedValueOnce({ kind: 'playlist', code: 'aBcDE90?unsafe=1' })
  await warm()
  expect(io.go).toHaveBeenCalledTimes(1)
  io.invoke.mockResolvedValueOnce(track)
  await warm()
  await vi.waitFor(() => expect(io.go).toHaveBeenLastCalledWith('player'))
  expect(io.playShared).toHaveBeenCalledOnce()
})

it('old inbox read and old track lookup are fenced even after A → B → A', async () => {
  const old = gate<unknown>()
  io.invoke.mockReturnValueOnce(old.promise)
  await watchSharedLinks()
  await vi.waitFor(() => expect(io.invoke).toHaveBeenCalledOnce())
  io.account.user.id = 'B'; invalidateImportScope()
  io.account.user.id = 'A'; invalidateImportScope()
  old.resolve(playlist)
  const pending = gate<typeof item[]>()
  io.cached.mockReturnValueOnce(pending.promise)
  io.invoke.mockResolvedValueOnce(track)
  await warm()
  await vi.waitFor(() => expect(io.cached).toHaveBeenCalledOnce())
  expect(io.go).not.toHaveBeenCalled()
  io.account.user.id = 'B'; invalidateImportScope()
  io.account.user.id = 'A'; invalidateImportScope()
  pending.resolve([item])
  await new Promise(resolve => setTimeout(resolve, 0))
  expect(io.stream).not.toHaveBeenCalled()
  expect(io.playShared).not.toHaveBeenCalled()
  expect(io.go).not.toHaveBeenCalled()
  // A new explicit playlist navigation remains available on the current session.
  io.invoke.mockResolvedValueOnce(playlist)
  await warm()
  expect(io.go).toHaveBeenCalledExactlyOnceWith('shared', playlist.code)
})

const moment = { ref: item.ref, at: 62500, duration: 180000 }

it('открывает проверенную запись с отмеченной позиции', async () => {
  io.cached.mockResolvedValue([{...item, duration_ms: 180000}])
  await openMoment(moment, () => true)
  expect(io.playShared).toHaveBeenCalledOnce()
  expect(io.playShared.mock.calls[0][4]).toBe(62500)
})

it.each([{ via: { service: 'sp' } }, { preview: true }, { source: 'ym' }])('при другой версии предлагает начало и ждёт явного выбора', async stream => {
  io.cached.mockResolvedValue([{...item, duration_ms: 180000}])
  io.stream.mockResolvedValue(stream)
  await openMoment(moment, () => true)
  expect(io.playShared).not.toHaveBeenCalled()
  const action = io.toast.mock.calls[0][2]
  expect(action.label).toBe('Слушать с начала')
  await action.run()
  expect(io.playShared.mock.calls[0][4]).toBe(0)
})

it('переход в другой диалог отменяет поздний ответ и кнопку начала', async () => {
  let active = true
  const response = gate<unknown>()
  io.stream.mockReturnValue(response.promise)
  const pending = openMoment(moment, () => active)
  await vi.waitFor(() => expect(io.stream).toHaveBeenCalledOnce())
  active = false
  response.resolve({})
  await pending
  expect(io.playShared).not.toHaveBeenCalled()
  expect(io.toast).not.toHaveBeenCalled()
  active = true
  await openMoment(moment, () => active)
  active = false
  await io.toast.mock.calls[0][2].run()
  expect(io.playShared).not.toHaveBeenCalled()
})
