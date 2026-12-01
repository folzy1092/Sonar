import { describe, expect, it, vi } from 'vitest'

vi.mock('./server-api', () => ({ serverApi: async () => null }))
vi.mock('./account.svelte', () => ({ account: { signedIn: true } }))
vi.mock('./offline.svelte', () => ({ offline: { on: false } }))

import { artistRefOf, asTrack, ELSEWHERE_FRESH_MS, shouldOffer, type Elsewhere } from './home-server.svelte'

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
