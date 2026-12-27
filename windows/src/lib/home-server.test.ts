import { describe, expect, it, vi } from 'vitest'

const request = vi.hoisted(() => vi.fn())
vi.mock('./server-api', () => ({ serverApi: request }))
vi.mock('./account.svelte', () => ({ account: { signedIn: true } }))
vi.mock('./offline.svelte', () => ({ offline: { on: false } }))
const api = vi.hoisted(() => ({ cachedTracks: vi.fn(), fillTracks: vi.fn(), playlist: vi.fn(), limited: false }))
vi.mock('./my-subscription.svelte', () => ({ myQuotasOn: () => api.limited }))
vi.mock('./api', () => ({ api }))

import { accountScopeChanged } from './library-scope'
import { homeServer, artistRefOf, asTrack, ELSEWHERE_FRESH_MS, handoffQueue, shouldOffer, type Elsewhere } from './home-server.svelte'

const e = (ref = 'sc:1', at = 1000): Elsewhere => ({ state: { ref, position_ms: 5000, track: { title: 'zombie', artist: 'A' } }, updated_at: at, device: { name: 'iPhone', platform: 'ios' } })

describe('Продолжить с другого устройства', () => {
  it('свежее, другой трек — предлагаем; старое или то же, что играет, — нет', () => {
    expect(shouldOffer(e(), null, 2000)).toBe(true)
    expect(shouldOffer(e(), 'sc:1', 2000)).toBe(false)
    expect(shouldOffer(e('sc:1', 0), null, ELSEWHERE_FRESH_MS + 1)).toBe(false)
    expect(shouldOffer(null, null, 0)).toBe(false)
  })

  it('не переносит предложение после смены аккаунта, даже при позднем ответе', async () => {
    let finish!: (value: Elsewhere) => void
    const delayed = new Promise<Elsewhere>(resolve => { finish = resolve })
    request.mockImplementation(async (_: string, path: string) => path === 'player/elsewhere' ? delayed : null)
    homeServer.elsewhere = e('sc:3')
    homeServer.dismissedAt = 123
    const before = homeServer.load()
    accountScopeChanged(true)
    const cleared = [homeServer.elsewhere, homeServer.dismissedAt]
    finish(e('sc:4'))
    await before
    expect([cleared, homeServer.elsewhere]).toEqual([[null, 0], null])
  })

  it('поздний ответ не меняет более свежее предложение с того же устройства', async () => {
    let finish!: (value: Elsewhere) => void
    const delayed = new Promise<Elsewhere>(resolve => { finish = resolve })
    request.mockResolvedValueOnce(null).mockReturnValueOnce(delayed)
      .mockResolvedValueOnce(null).mockResolvedValueOnce(e('sc:6'))
    const before = homeServer.load()
    await homeServer.load()
    finish(e('sc:5'))
    await before
    expect(homeServer.elsewhere?.state.ref).toBe('sc:6')
  })

  it('берёт ref из состояния, если внутри подписи остался ref предыдущего трека', async () => {
    const elsewhere = e('sc:12')
    elsewhere.state.track = { title: 'Подпись', ref: 'sc:11' }
    expect(shouldOffer(elsewhere, null, 2000)).toBe(false)
    api.cachedTracks.mockResolvedValueOnce([])
    api.fillTracks.mockResolvedValueOnce({ tracks: [], failed: [] })
    const q = await handoffQueue(elsewhere)
    expect(q.tracks[q.index].ref).toEqual('sc:12')
  })

  it('карточка → трек', () => {
    expect(asTrack({ ref: 'ym:1', title: 't', artist: 'a' })).toMatchObject({ ref: 'ym:1', title: 't', artists: [], available: true })
  })
})

describe('artistRefOf', () => {
  const a = (ref: string, name: string) => ({ ref, name, avatar_url: null })
  it('находит исполнителя чарта по имени, иначе берёт первого', () => {
    expect(artistRefOf({ artists: [a('sc:u1', 'Feat'), a('sc:u2', 'Одиссея')] }, ' одиссея ')).toBe('sc:u2')
    expect(artistRefOf({ artists: [a('sc:u1', 'Feat')] }, 'Другой')).toBe('sc:u1')
  })
  it('без исполнителей с ref — null', () => {
    expect(artistRefOf({ artists: [a('', 'X')] }, 'X')).toBeNull()
    expect(artistRefOf(undefined, 'X')).toBeNull()
  })
})

describe('handoffQueue', () => {
  const tr = (ref: string, title = ref) => ({ ...asTrack({ ref, title, artist: 'A' }), album: null })
  const queued = (refs: string[], index: number, cards: { ref: string; title: string }[] = []): Elsewhere => ({
    ...e(refs[index]),
    state: { ref: refs[index], position_ms: 0, track: { title: refs[index], artist: 'A' }, queue: refs, queue_index: index, queue_total: refs.length + 10 },
    tracks: cards.map((c) => ({ ...c, artist: 'A', duration_ms: null, cover_url: null })),
  })

  it('кэш ПК важнее карточек сервера, недостающее дотягивает сервис, порядок — как в очереди', async () => {
    api.cachedTracks.mockResolvedValueOnce([tr('sc:2', 'из кэша')])
    api.fillTracks.mockResolvedValueOnce({ tracks: [tr('sc:3', 'из сервиса')], failed: [] })
    const q = await handoffQueue(queued(['sc:1', 'sc:2', 'sc:3'], 1, [{ ref: 'sc:1', title: 'с сервера' }, { ref: 'sc:2', title: 'старое' }]))
    expect(q.tracks.map((t) => t.title)).toEqual(['с сервера', 'из кэша', 'из сервиса'])
    expect(q.index).toBe(1)
    expect(q.more).toBe(10)
    expect(api.fillTracks).toHaveBeenCalledWith(['sc:3'])
  })

  it('сервис упал — дальше не спрашиваем, остаётся то, что есть', async () => {
    api.cachedTracks.mockRejectedValueOnce(new Error('нет базы'))
    api.fillTracks.mockReset().mockRejectedValueOnce(new Error('сеть'))
    const refs = Array.from({ length: 120 }, (_, i) => `sc:${i}`)
    const q = await handoffQueue(queued(refs, 0))
    expect(api.fillTracks).toHaveBeenCalledTimes(1)
    expect(q.tracks.map((t) => t.ref)).toEqual(['sc:0'])
  })

  it('долгий сервис не держит запуск дольше срока', async () => {
    api.cachedTracks.mockResolvedValueOnce([])
    api.fillTracks.mockReset().mockReturnValue(new Promise(() => {}))
    const q = await handoffQueue(queued(['sc:1', 'sc:2'], 0), 20)
    expect(q.tracks.map((t) => t.ref)).toEqual(['sc:1'])
  })
})

describe('Продолжение обычного списка по окну старой версии', () => {
  const ref = (k: number) => 'sc:' + (k === 501 ? 50 : k)
  const source = (n: number) => ({ ...asTrack({ ref: ref(n), title: 'Трек ' + n }), item_id: 'k' + n, added_at: n })
  const playlist = {
    id: 'pl_one', owner: null, collaborators: [], tracks: Array.from({ length: 505 }, (_, i) => source(i + 1)),
  }
  function offer(keys: number[], at: number): Elsewhere {
    const window = e(ref(keys[at]))
    Object.assign(window.state, { context: 'playlist:pl_one', queue: keys.map(ref), queue_index: at, queue_total: 505 })
    return window
  }

  it('по соседям различает 50 и 501, проверяет сохранённую границу перед чтением карточек', async () => {
    api.limited = true
    api.cachedTracks.mockClear()
    api.fillTracks.mockClear()
    api.playlist.mockResolvedValue(playlist)
    const first = await handoffQueue(offer([49, 50, 51], 1))
    expect(first.tracks).toEqual(playlist.tracks.slice(48, 51))
    expect(first.index).toBe(1)
    const edge = await handoffQueue(offer([499, 500, 501], 1))
    expect(edge.tracks).toEqual(playlist.tracks.slice(498, 500))
    expect(edge.index).toBe(1)
    const denied = await handoffQueue(offer([500, 501, 502], 1))
    expect(denied).toMatchObject({ blocked: 'limit', tracks: [] })
    expect(api.cachedTracks).not.toHaveBeenCalled()
    expect(api.fillTracks).not.toHaveBeenCalled()
  })

  it('не присваивает ID по одному ref, разорванному окну, повтору всего окна и чужому ID плейлиста', async () => {
    api.limited = true
    api.playlist.mockResolvedValue(playlist)
    for (const keys of [[50], [100], [49, 100], [51, 50, 49]]) {
      expect(await handoffQueue(offer(keys, 0))).toMatchObject({ blocked: 'unknown', tracks: [] })
    }
    const tracks = [...playlist.tracks, ...[49, 50, 51].map(n => ({ ...source(n), item_id: 'other' + n }))]
    api.playlist.mockResolvedValueOnce({ ...playlist, tracks })
    expect(await handoffQueue(offer([49, 50, 51], 1))).toMatchObject({ blocked: 'unknown', tracks: [] })
    api.playlist.mockResolvedValueOnce({ ...playlist, id: 'pl_other' })
    expect(await handoffQueue(offer([49, 50, 51], 1))).toMatchObject({ blocked: 'unknown', tracks: [] })
  })

  it('у совместного списка нет границы личного, даже когда прежний клиент прислал только один ref', async () => {
    api.limited = true
    api.playlist.mockResolvedValueOnce({ ...playlist, collaborators: [{ username: 'friend' }] })
    api.cachedTracks.mockResolvedValueOnce([source(501)])
    expect((await handoffQueue(offer([501], 0))).tracks).toHaveLength(1)
  })

  it('прежний путь без контекста, для Любимых и при выключенной квоте не читает чужой список', async () => {
    api.playlist.mockClear()
    for (const context of [null, 'favorites', 'playlist:pl_one']) {
      const input = offer([501], 0)
      input.state.context = context
      api.limited = context !== 'playlist:pl_one'
      api.cachedTracks.mockResolvedValueOnce([source(501)])
      const q = await handoffQueue(input)
      expect(q.tracks).toHaveLength(1)
      expect(q.blocked).toBeUndefined()
    }
    expect(api.playlist).not.toHaveBeenCalled()
  })
})
