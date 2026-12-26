import { beforeEach, expect, it, vi } from 'vitest'
import { accountScopeChanged } from '../lib/library-scope'
import type { Track } from '../lib/api'
import { wave } from './my-wave.svelte'

const f = vi.hoisted(() => ({
  signedOut: () => {},
  account: { user: { id: 'a' }, signedIn:true, sessionGeneration: 1, onSignedOut: (cb: () => void) => { f.signedOut = cb } },
  api: { waveFeedback: vi.fn(), wavePortion: vi.fn(), dislikedRefs: vi.fn().mockResolvedValue([]) },
  player: { context: '', order: [0], entryIds: [1], pos: 0, tracks: [] as Track[], current: null as Track | null, next: vi.fn(), onTrackEnd: () => {} },
  toast: { show: vi.fn() },
}))
vi.mock('../lib/api', () => ({ api:f.api, errorText: String }))
vi.mock('../lib/account.svelte', () => ({ account:f.account }))
vi.mock('./player.svelte', () => ({ player:f.player }))
vi.mock('../lib/first-artists.svelte', () => ({firstArtists: { selected: [] }}))
vi.mock('../lib/telemetry.svelte', () => ({telemetry: { mixGeneration: null }}))
vi.mock('../lib/toast.svelte', () => ({toast:f.toast}))
vi.mock('../lib/library.svelte', () => ({library:{isLiked: () => false}}))
vi.mock('../lib/recap-music', () => ({RECAP_CONTEXT:'recap'}))
vi.mock('../lib/i18n.svelte', () => ({t: (s:string) => s}))
vi.mock('../lib/settings.svelte', () => ({settings: { mirror: vi.fn(), get: () => undefined, waveOptionsRevision:0 }}))
vi.mock('../lib/offline.svelte', () => ({ offline: { on: false, onChange: () => {} } }))

beforeEach(async () => {
  f.account.user = { id: 'a' }
  f.player.context = ''
  f.player.current = null
  f.player.next.mockClear()
  f.toast.show.mockClear()
  f.api.waveFeedback.mockReset().mockResolvedValue(undefined)
  f.api.wavePortion.mockReset().mockResolvedValue([])
  f.api.dislikedRefs.mockReset().mockResolvedValue([])
  wave.init()
  accountScopeChanged(true)
  await Promise.resolve()
})

function change() {
  accountScopeChanged(true)
  f.account.sessionGeneration++
  f.signedOut()
  accountScopeChanged(true)
  f.account.sessionGeneration++
  f.account.user = { id:'b' }
}
const tr = (ref:string) => ({ ref, title:ref, artist:'A', available:true } as Track)

it('запоздалый список «Больше не предлагать» не попадает от A к B', async () => {
  let resolve!: (v: string[]) => void
  f.api.dislikedRefs.mockImplementationOnce(() => new Promise(done => {resolve=done}))
  accountScopeChanged(false)
  change()
  resolve(['sc:101'])
  await Promise.resolve()
  await Promise.resolve()
  expect(wave.isDisliked('sc:101')).toBe(false)
})

it('подтверждение старого отказа не переключает тот же трек у B', async () => {
  let resolve!: () => void
  f.api.waveFeedback.mockImplementationOnce(() => new Promise<void>(done => {resolve=done}))
  const delayed = wave.dislike(tr('sc:201'))
  change()
  f.player.current = tr('sc:201')
  resolve()
  await delayed
  expect(f.player.next).not.toHaveBeenCalled()
  expect(wave.isDisliked('sc:201')).toBe(false)
})

it('при пополнении восстановленного Mix B не передаются seed, история и исключения A', async () => {
  wave.seed = tr('sc:301')
  wave['served'].add('sc:302')
  wave['sid'] = 'old-sid'
  wave['good'] = [tr('sc:303')]
  change()
  f.player.context = 'wave'
  f.player.tracks = [tr('sc:401')]
  await wave.more()
  expect(f.api.wavePortion).toHaveBeenCalledTimes(1)
  const req = f.api.wavePortion.mock.calls[0][0]
  expect(JSON.stringify(req)).not.toMatch(/sc:30|old-sid/)
})

it('свежий выбор B переживает чтение базы, остальные отметки B восстанавливаются', async () => {
  let resolve!: (v: string[]) => void
  f.api.dislikedRefs.mockImplementationOnce(() => new Promise(done => { resolve = done }))
  accountScopeChanged(true)
  await wave.dislike(tr('sc:501'))
  resolve(['sc:502'])
  await Promise.resolve()
  await Promise.resolve()
  expect(wave.isDisliked('sc:501')).toBe(true)
  expect(wave.isDisliked('sc:502')).toBe(true)
})

it('поздняя ошибка из прошлого входа не отменяет решение B и не показывает ему сбой', async () => {
  let reject!: (e: Error) => void
  f.api.waveFeedback.mockImplementationOnce(() => new Promise((_, fail) => { reject = fail }))
  const old = wave.dislike(tr('sc:601'))
  change()
  await wave.dislike(tr('sc:601'))
  f.toast.show.mockClear()
  reject(new Error('old'))
  await old
  expect(wave.isDisliked('sc:601')).toBe(true)
  expect(f.toast.show).not.toHaveBeenCalled()
})

it('новая команда отменяет прежний переход, даже когда пользователь тот же', async () => {
  let resolve!: () => void
  f.player.current = tr('sc:701')
  f.api.waveFeedback.mockImplementationOnce(() => new Promise<void>(done => { resolve = done }))
  const old = wave.dislike(f.player.current)
  await wave.dislike(f.player.current)
  resolve()
  await old
  expect(wave.isDisliked('sc:701')).toBe(false)
  expect(f.player.next).not.toHaveBeenCalled()
})

it('возврат в A не даёт старой порции сменить обложки, убрать ожидание или возобновить подбор', async () => {
  let resolve!: (v:Track[]) => void, newest!: (v:Track[]) => void
  f.api.wavePortion.mockImplementationOnce(() => new Promise(done => { resolve = done }))
    .mockImplementationOnce(() => new Promise(done => { newest = done }))
  const old = wave.prefetch(true)
  change()
  accountScopeChanged(true)
  f.account.user = { id:'a' }
  const current = wave.prefetch(true)
  resolve([tr('sc:801')])
  await old
  expect(wave.covers).toEqual([])
  expect(wave.loading).toBe(true)
  newest([tr('sc:802')])
  await current
  expect(wave.covers).toEqual([tr('sc:802')])
  expect(wave.loading).toBe(false)
})
