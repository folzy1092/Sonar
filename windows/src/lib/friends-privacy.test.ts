import { expect, it, vi } from 'vitest'
import { accountScopeChanged } from './library-scope'
import { friends } from './friends.svelte'

const fake = vi.hoisted(() => ({
  serverApi: vi.fn(), account: { signedIn: true, sessionGeneration: 1, user: { id: 'a' } }, offline: { on: false },
}))
vi.mock('./account.svelte', () => ({ account: fake.account }))
vi.mock('./offline.svelte', () => ({ offline: fake.offline }))
vi.mock('./server-api', () => ({ serverApi: fake.serverApi, nick: (s:string) => s }))
vi.mock('./sonar-connection', () => ({ SONAR_REQUEST_FAILED: 'failed', sonarFailureKey: () => 'failed' }))
vi.mock('./public-profile', () => ({ verifiedServerArtist: (x:unknown) => x }))
vi.mock('./friends-core', () => ({ fromServerProfile: (x:unknown) => x }))

function change(id: string) {
  fake.account.sessionGeneration++
  accountScopeChanged(true)
  fake.account.user = { id }
}
function answer(id: string) {
  return { friends: [{ user: { username: id }, now_playing: { title: id } }], now: 1, incoming: [{ id }], outgoing: [{ id }] }
}

it('смена владельца немедленно убирает список друзей и открытые карточки воспроизведения', async () => {
  change('a')
  fake.serverApi.mockResolvedValue(answer('old'))
  await Promise.all([friends.loadNow(), friends.refresh()])
  expect(friends.now).toHaveLength(1)
  change('b')
  expect(friends.now).toEqual([])
  expect(friends.list).toBeNull()
  expect(friends.incoming).toEqual([])
})

it.each(['b', 'a'])('поздние ответы старого входа A не заменяют данные нового входа %s', async id => {
  change('a')
  let resolve!: (v:unknown) => void
  const delayed = new Promise(done => { resolve = done })
  fake.serverApi.mockReturnValue(delayed)
  const old = Promise.all([friends.loadNow(), friends.refresh()])
  change('b')
  if (id === 'a') change('a')
  fake.serverApi.mockResolvedValue(answer('current'))
  await Promise.all([friends.loadNow(), friends.refresh()])
  resolve(answer('old'))
  await old
  expect(friends.now).toEqual(answer('current').friends)
  expect(friends.list).toEqual(answer('current').friends)
  expect(friends.incoming).toEqual([{ id: 'current' }])
  expect(friends.outgoing).toEqual([{ id: 'current' }])
})

it.each(['block', 'remove'] as const)('после %s старые треки не возвращаются даже при отказе обновления', async action => {
  change('a')
  fake.serverApi.mockResolvedValue(answer('old'))
  await Promise.all([friends.loadNow(), friends.refresh()])
  let resolve!: (v: unknown) => void
  fake.serverApi.mockReturnValueOnce(new Promise(done => { resolve = done }))
  const late = friends.loadNow()
  fake.serverApi.mockResolvedValueOnce(null).mockRejectedValue(new Error('offline'))
  await friends[action]('old')
  resolve(answer('old'))
  await late
  expect(friends.now).toEqual([])
  expect(friends.list).toBeNull()
  expect(friends.serverNow).toBe(0)
  expect(friends.receivedAt).toBe(0)
})
