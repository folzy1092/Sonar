import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import type { Track } from '../lib/api'
import { accountScopeChanged } from '../lib/library-scope'
import { dayKey } from '../lib/home-mixes'
import { home } from './home-data.svelte'
import { mixes } from './mixes.svelte'

const f = vi.hoisted(() => ({
  account: { signedIn: true, server: 'https://test.invalid', user: { id: 'owner-a' } },
  session: { stamp: 'proof', seed: null as Track | null },
  api: {
    recentTracks: vi.fn(), daypartMix: vi.fn(), servicesStatus: vi.fn(), homeReleases: vi.fn(),
    similarTracks: vi.fn(), dislikedRefs: vi.fn(), favorites: vi.fn(), stats: vi.fn(),
    smartPreview: vi.fn(), likedCatalog: vi.fn(),
  },
}))
vi.mock('../lib/api', () => ({ api: f.api }))
vi.mock('../lib/account.svelte', () => ({ account: f.account }))
vi.mock('../lib/artist-map/api', () => ({ relatedLookup: async () => () => [] }))
vi.mock('../lib/artist-prefs.svelte', () => ({ artistTaste: { prefs: {}, isNever: () => false } }))
vi.mock('../lib/first-artists.svelte', () => ({ firstArtists: { selected: [] } }))
vi.mock('../lib/offline.svelte', () => ({ offline: { on: false } }))
vi.mock('../lib/i18n.svelte', () => ({ t: (s: string) => s }))
vi.mock('../player/my-wave.svelte', () => ({ wave: { isDisliked: () => false } }))
vi.mock('../lib/settings.svelte', () => ({ settings: {
  loaded: true, loadFailed: false, verifiedProfileStamp: () => f.session.stamp || undefined,
  get: (key: string) => key === 'home.similar_seed' ? f.session.seed : undefined,
} }))

const cache = new Map<string, string>()
const getItem = vi.fn((key: string) => cache.get(key) ?? null)
const setItem = vi.fn((key: string, value: string) => cache.set(key, value))
const track = (id: number): Track => ({
  ref: 'sc:' + id, title: 'Song ' + id, artist: 'Author ' + id, artists: [], album: null,
  duration_ms: 180000, cover_url: null, url: null, explicit: false, available: true,
})
function pending<T>() {
  let done!: (value: T) => void
  const result = new Promise<T>(resolve => { done = resolve })
  return { result, done }
}
function change(id: string, changed = true) {
  // Как в Account.apply, подписчики срабатывают до записи имени нового владельца.
  accountScopeChanged(changed)
  f.account.user = { id }
  f.session.seed = null
}

beforeEach(() => {
  vi.stubGlobal('localStorage', { getItem, setItem })
  cache.clear()
  vi.clearAllMocks()
  for (const method of Object.values(f.api)) method.mockReset().mockResolvedValue([])
  f.api.smartPreview.mockResolvedValue({ tracks: [] })
  f.api.stats.mockResolvedValue(null)
  f.account.signedIn = true
  f.account.server = 'https://test.invalid'
  f.session.stamp = 'proof'
  change('owner-a')
})
afterEach(() => {
  vi.unstubAllGlobals()
  accountScopeChanged(true)
})

it('P03 при смене пользователя сразу очищаются приветствие, подборки, причины и 15-минутный кэш', async () => {
  f.api.homeReleases.mockResolvedValue([{ ref: 'album-a' }])
  await home.loadReleases()
  home.account = { connected: true, name: 'Owner A', avatar_url: null }
  home.recent = [track(1)]
  home.mix = home.similar = mixes.newTracks = mixes.like = mixes.fresh = mixes.capsule = [track(2)]
  home.similarArtists = [{ ref: 'artist-a', name: 'A', avatar_url: null }]
  mixes.reasons = { 'sc:1': { seeds: ['old'], near: null } }
  mixes.capsuleSlots = { 'sc:1': 'stale' }
  change('owner-b')
  expect(home.account).toBeNull()
  for (const list of [home.releases, home.recent, home.mix, home.similar, home.similarArtists, mixes.newTracks, mixes.like, mixes.fresh, mixes.capsule]) expect(list).toEqual([])
  expect(mixes.reasons).toEqual({})
  expect(mixes.capsuleSlots).toEqual({})
  f.api.homeReleases.mockResolvedValue([{ ref: 'album-b' }])
  await home.loadReleases()
  expect(home.releases).toEqual([{ ref: 'album-b' }])
})

it('A → B → A не принимает старую историю и не начинает последующие запросы', async () => {
  const old = pending<Track[]>()
  f.api.recentTracks.mockReturnValueOnce(old.result)
  f.api.daypartMix.mockResolvedValueOnce([track(1)])
  const loading = home.load()
  change('owner-b')
  change('owner-a')
  old.done([track(2)])
  await loading
  expect(home.recent).toEqual([])
  expect(home.mix).toEqual([])
  expect(f.api.servicesStatus).not.toHaveBeenCalled()
  expect(f.api.homeReleases).not.toHaveBeenCalled()
  expect(f.api.similarTracks).not.toHaveBeenCalled()
})

it('старый запрос не снимает ожидание релизов следующего владельца', async () => {
  const first = pending<unknown[]>(), second = pending<unknown[]>()
  f.api.homeReleases.mockReturnValueOnce(first.result).mockReturnValueOnce(second.result)
  const a = home.loadReleases()
  change('owner-b')
  const b = home.loadReleases()
  first.done([{ ref: 'old' }])
  await a
  expect(home.releasesLoading).toBe(true)
  expect(home.releases).toEqual([])
  second.done([{ ref: 'current' }])
  await b
  expect(home.releases).toEqual([{ ref: 'current' }])
})

it('поздние ответы подключения и похожих треков не возвращаются при повторном входе', async () => {
  const account = pending<unknown>(), related = pending<Track[]>()
  f.api.recentTracks.mockResolvedValue([track(4)])
  f.api.servicesStatus.mockReturnValue(account.result)
  f.api.similarTracks.mockReturnValue(related.result)
  await home.load()
  expect(f.api.similarTracks).toHaveBeenCalled()
  change('owner-b')
  change('owner-a')
  account.done({ soundcloud: { connected: true, name: 'stale' } })
  related.done([track(5)])
  await Promise.all([account.result, related.result])
  await new Promise(resolve => setTimeout(resolve, 0))
  expect(home.account).toBeNull()
  expect(home.similar).toEqual([])
  expect(home.similarArtists).toEqual([])
})

it('история устарела ещё до запроса рекомендаций', async () => {
  const history = pending<Track[]>()
  f.api.recentTracks.mockReturnValueOnce(history.result)
  const old = mixes.load(true)
  change('owner-b')
  history.done([track(1)])
  await old
  expect(f.api.similarTracks).not.toHaveBeenCalled()
  expect(f.api.smartPreview).not.toHaveBeenCalled()
  expect(setItem).not.toHaveBeenCalled()
})

it('повторное подтверждение A отменяет старый запрос, сохраняя показанную медиатеку A', async () => {
  home.recent = [track(9)]
  const response = pending<Track[]>()
  f.api.similarTracks.mockReturnValue(response.result)
  const old = mixes.loadLike()
  change('owner-a', false)
  response.done([track(10)])
  await old
  expect(home.recent).toEqual([track(9)])
  expect(mixes.like).toEqual([])
  expect(setItem).not.toHaveBeenCalled()
})

it('поздняя капсула дня не доходит до нового пользователя и не начинает следующий поиск', async () => {
  const capsule = pending<{ tracks: Track[] }>()
  f.api.smartPreview.mockReturnValue(capsule.result)
  const old = mixes.load(true)
  await vi.waitFor(() => expect(f.api.smartPreview).toHaveBeenCalled())
  change('owner-b')
  f.session.seed = track(9)
  capsule.done({ tracks: [track(1)] })
  await old
  expect(mixes.capsule).toEqual([])
  expect(f.api.similarTracks).not.toHaveBeenCalled()
})

it('общая запись v3 игнорируется, дневной кэш раздельный по серверу и владельцу', async () => {
  cache.set('sonar.home-mixes.v3', JSON.stringify({ day: dayKey(), new: [track(13)], why: {} }))
  await mixes.load()
  expect(mixes.newTracks).toEqual([])
  expect(getItem).not.toHaveBeenCalledWith('sonar.home-mixes.v3')
  const key = setItem.mock.calls.at(-1)?.[0]
  expect(key).toBeTruthy()
  expect(key).not.toContain(f.session.stamp)
  expect(key).not.toContain('owner-a')
  cache.set(key!, JSON.stringify({ day: dayKey(), new: [track(15)], why: {} }))
  change('owner-b')
  await mixes.load()
  expect(mixes.newTracks).toEqual([])
  change('owner-a')
  f.account.server = 'https://other.invalid'
  await mixes.load()
  expect(mixes.newTracks).toEqual([])
  change('owner-a')
  f.account.server = 'https://test.invalid'
  f.session.stamp = 'renewed'
  await mixes.load()
  expect(mixes.newTracks).toEqual([track(15)])
})

it('без подтверждённой области нет чтения и записи постоянного кэша', async () => {
  f.session.stamp = ''
  f.session.seed = track(1)
  f.api.similarTracks.mockResolvedValue([track(5)])
  await mixes.load()
  expect(mixes.like).toEqual([track(5)])
  expect(getItem).not.toHaveBeenCalled()
  expect(setItem).not.toHaveBeenCalled()
  change('owner-a', false)
  expect(mixes.like).toEqual([])
})

it('последнее открытие Главной выигрывает у старого ответа той же сессии', async () => {
  const old = pending<Track[]>()
  f.api.recentTracks.mockReturnValueOnce(old.result).mockResolvedValueOnce([track(7)])
  f.api.daypartMix.mockResolvedValueOnce([track(2)]).mockResolvedValueOnce([track(8)])
  const first = home.load()
  expect(await home.load()).toBe(true)
  old.done([track(1)])
  expect(await first).toBe(false)
  expect(home.recent).toEqual([track(7)])
  expect(home.mix).toEqual([track(8)])
  expect(f.api.servicesStatus).toHaveBeenCalledTimes(1)
})

it('после смены области не сохраняется запоздалая подборка, даже если ключ ещё вычислялся', async () => {
  const digest = pending<ArrayBuffer>()
  const computing = vi.spyOn(crypto.subtle, 'digest').mockReturnValueOnce(digest.result)
  try {
    const old = mixes.load(true)
    await vi.waitFor(() => expect(computing).toHaveBeenCalled())
    change('owner-b')
    change('owner-a')
    digest.done(new ArrayBuffer(32))
    await old
    expect(setItem).not.toHaveBeenCalled()
    expect(f.api.smartPreview).not.toHaveBeenCalled()
  } finally {
    computing.mockRestore()
  }
})

it('после смены пользователя старые рекомендации не сохраняют причины и не запускают капсулу', async () => {
  const response = pending<Track[]>()
  f.api.recentTracks.mockResolvedValue([track(8)])
  f.api.similarTracks.mockReturnValueOnce(response.result)
  const old = mixes.load(true)
  await vi.waitFor(() => expect(f.api.similarTracks).toHaveBeenCalled())
  change('owner-b')
  response.done([track(9)])
  await old
  expect(mixes.newTracks).toEqual([])
  expect(mixes.reasons).toEqual({})
  expect(f.api.smartPreview).not.toHaveBeenCalled()
  expect(setItem).not.toHaveBeenCalled()
})

it('ответ, начатый до подтверждения профиля, остаётся только в памяти', async () => {
  f.session.stamp = ''
  const response = pending<Track[]>()
  f.api.recentTracks.mockReturnValueOnce(response.result)
  const loading = mixes.load(true)
  f.session.stamp = 'verified'
  response.done([track(8)])
  await loading
  expect(setItem).not.toHaveBeenCalled()
})
