import { describe, expect, it, vi } from 'vitest'

vi.mock('./server-api', () => ({ serverApi: async () => null }))
vi.mock('./account.svelte', () => ({ account: { signedIn: true } }))
vi.mock('./offline.svelte', () => ({ offline: { on: false } }))
const api = vi.hoisted(() => ({ cachedTracks: vi.fn(), fillTracks: vi.fn() }))
vi.mock('./api', () => ({ api }))

import { artistRefOf, asTrack, ELSEWHERE_FRESH_MS, handoffQueue, shouldOffer, type Elsewhere } from './home-server.svelte'

const e = (ref = 'sc:1', at = 1000): Elsewhere => ({ state: { ref, position_ms: 5000, track: { title: 'zombie', artist: 'A' } }, updated_at: at, device: { name: 'iPhone', platform: 'ios' } })

describe('Продолжить с другого устройства', () => {
  it('свежее, другой трек — предлагаем; старое или то же, что играет, — нет', () => {
    expect(shouldOffer(e(), null, 2000)).toBe(true)
    expect(shouldOffer(e(), 'sc:1', 2000)).toBe(false)
    expect(shouldOffer(e('sc:1', 0), null, ELSEWHERE_FRESH_MS + 1)).toBe(false)
    expect(shouldOffer(null, null, 0)).toBe(false)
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
