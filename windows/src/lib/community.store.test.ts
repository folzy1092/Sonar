import { SONAR_REQUEST_FAILED } from './sonar-connection'
import { beforeEach, describe, expect, it, vi } from 'vitest'

const calls: { path: string; resolve: (v: unknown) => void }[] = []
vi.mock('./server-api', () => ({
  serverApi: (_m: string, path: string) => new Promise((resolve) => calls.push({ path, resolve })),
}))
const acc = { signedIn: true, user: { username: 'me' } as { username: string } | null }
vi.mock('./account.svelte', () => ({ account: acc }))
vi.mock('./offline.svelte', () => ({ offline: { on: false } }))

const { community } = await import('./community.svelte')

const answer = (period: string) => ({ period, scope: 'all', updated_at: 1, items: [{ pos: 1, user: { username: period }, hours: 1, plays: 1 }], me: null })
const tick = () => new Promise((r) => setTimeout(r, 0))

describe('хранилище «Сообщество»', () => {
  beforeEach(() => {
    calls.length = 0
    acc.user = { username: 'me' }
  })

  it('поздний ответ прошлого периода не перетирает взятое из кэша', async () => {
    const week = community.loadListeners('week', 'all', 10)
    calls[0].resolve(answer('week'))
    await week
    const month = community.loadListeners('month', 'all', 10) // запрос ушёл
    await community.loadListeners('week', 'all', 10) // обратно — из кэша
    expect(community.listeners?.data?.period).toBe('week')
    calls[1].resolve(answer('month'))
    await month
    expect(community.listeners?.key).toBe(community.keyFor('week', 'all', 10))
    expect(community.listeners?.data?.period).toBe('week')
  })

  it('сбой — пусто и failed для этого ключа, а не старые цифры', async () => {
    const p = community.loadListeners('all', 'friends', 10)
    calls.at(-1)!.resolve(null)
    await p
    expect(community.listeners).toEqual({ key: community.keyFor('all', 'friends', 10), data: null, failed: true, issue: SONAR_REQUEST_FAILED })
  })

  it('смена аккаунта сбрасывает таблицу, ответ для прошлого не ложится', async () => {
    const p = community.loadListeners('month', 'friends', 50)
    acc.user = { username: 'other' }
    calls.at(-1)!.resolve(answer('month'))
    await p
    await tick()
    expect(community.listeners?.key.startsWith('other|')).not.toBe(true)
    void community.loadListeners('week', 'all', 10)
    expect(community.listeners?.key.startsWith('other|') ?? true).toBe(true)
  })
})

describe('общие плейлисты', () => {
  it('ошибка не кешируется как пустая выдача; явный повтор может успешно вернуть пустой список', async () => {
    acc.user = { username: 'playlists' }
    const p = community.loadPlaylists()
    expect(community.playlists).toBeNull()
    calls.at(-1)!.resolve(null)
    await p
    expect(community.playlists).toBeNull()
    expect(community.playlistIssue).toBe(SONAR_REQUEST_FAILED)
    const retry = community.loadPlaylists()
    expect(community.playlistIssue).toBeNull()
    calls.at(-1)!.resolve({ items: [] })
    await retry
    expect(community.playlists).toEqual([])
    expect(community.playlistIssue).toBeNull()
  })
  it('ответ между двумя входами того же владельца не меняет новый список', async () => {
    const { accountScopeChanged } = await import('./library-scope')
    acc.user = { username: 'a' }
    const old = community.loadPlaylists(), first = calls.at(-1)!
    accountScopeChanged(true)
    acc.user = { username: 'b' }
    const other = community.loadPlaylists(), middle = calls.at(-1)!
    accountScopeChanged(true)
    acc.user = { username: 'a' }
    const current = community.loadPlaylists()
    calls.at(-1)!.resolve({ items: [{ code: 'current' }] })
    await current
    first.resolve({ items: [{ code: 'old' }] }); middle.resolve(null)
    await Promise.all([old, other])
    expect(community.playlists?.map(p => p.code)).toEqual(['current'])
    expect(community.playlistIssue).toBeNull()
  })
})
