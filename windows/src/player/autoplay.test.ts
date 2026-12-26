import { beforeEach, describe, expect, it, vi } from 'vitest'
import type { Track } from '../lib/api'

const dependencies = vi.hoisted(() => ({
  account: { sessionGeneration: 0 },
  player: { context: 'favorites', entryIds: [1], repeat: 'off', fixedTempoActive: false, tracks: [] as Track[], order: [0], autoRefs: new Set<string>(), addToQueue: vi.fn() },
  offline: { on: false, pool: vi.fn() },
  api: { similarTracks: vi.fn() },
}))
vi.mock('../lib/account.svelte', () => ({ account: dependencies.account }))
vi.mock('./player.svelte', () => ({ player: dependencies.player }))
vi.mock('./my-wave.svelte', () => ({ wave: { isDisliked: () => false }, WAVE_CONTEXT: 'wave' }))
vi.mock('../lib/api', () => ({ api: dependencies.api }))
vi.mock('../lib/offline.svelte', () => ({ offline: dependencies.offline }))
vi.mock('../lib/settings.svelte', () => ({ settings: { get: () => true, set: () => {} } }))
vi.mock('../lib/artist-prefs.svelte', () => ({ artistTaste: { isNever: () => false } }))

const { autoplay, autoplaySeeds, freshSimilar } = await import('./autoplay.svelte')

const tr = (ref: string, available = true) =>
  ({ ref, title: ref, artist: 'a', artists: [], album: null, duration_ms: 1, cover_url: null, url: null, explicit: false, available, plays: null, tags: null }) as never
const recording = (
  ref: string, artistRef: string, artist: string, title = 'Under Your Spell', duration_ms = 211_000, available = true,
): Track => ({
  ref, title, artist, duration_ms, available, artists: [{ ref: artistRef, name: artist, avatar_url: null }],
  album: null, cover_url: null, url: null, explicit: false,
})
const refs = (l: { ref: string }[]) => l.map((t) => t.ref)

describe('freshSimilar', () => {
  it('чередует сиды, без очереди, 👎, недоступных и повторов, не больше n', () => {
    const a = [tr('s1'), tr('q1'), tr('s3'), tr('s4', false)]
    const b = [tr('s1'), tr('d1'), tr('s5'), tr('s6')]
    const out = freshSimilar([a, b], [tr('q1')], (r) => r === 'd1', 3)
    expect(refs(out)).toEqual(['s1', 's3', 's5'])
  })
  it('артисты «Никогда» пропускаются, как 👎', () => {
    const a = [tr('s1'), tr('n1'), tr('s2')]
    const out = freshSimilar([a], [], () => false, 5, (t) => t.ref.startsWith('n'))
    expect(refs(out)).toEqual(['s1', 's2'])
  })
  it('убирает зеркало и подписанный перезалив из новых похожих, не занимая лимит', () => {
    const original = recording('sc:1', 'sca:101', 'Artist A')
    const mirror = recording('ym:1', 'yma:101', ' artist a ', 'Under  Your Spell', 214_000)
    const reupload = recording('sc:2', 'sca:202', 'Repost Channel', 'Artist A — Under Your Spell')
    const distinct = recording('ym:2', 'yma:303', 'Artist B')
    const next = recording('sc:3', 'sca:101', 'Artist A', 'Other Song')
    const queue = [original, original, original]
    expect(refs(freshSimilar([[mirror, next], [reupload, distinct]], queue, () => false, 2))).toEqual([next.ref, distinct.ref])
    expect(refs(queue)).toEqual([original.ref, original.ref, original.ref])
    expect(freshSimilar([[original]], [reupload], () => false, 2)).toEqual([])
  })

  it('сохраняет другие версии, различимых исполнителей и неуверенные совпадения', () => {
    const original = recording('sc:1', 'sca:101', 'Artist A')
    const kai = recording('sc:4', 'sca:101', 'Artist A', 'Under Your Spell (Kai Remix)')
    const jay = recording('ym:3', 'yma:101', 'Artist A', 'Under Your Spell (Jay Remix)')
    const slowed = recording('sc:5', 'sca:101', 'Artist A', 'Under Your Spell (Slowed)')
    const sameNameOtherArtist = recording('sc:6', 'sca:606', 'Artist A')
    const sameArtistOtherDuration = recording('ym:4', 'yma:101', 'Artist A', 'Under Your Spell', 214_001)
    const unknownDuration = recording('ym:5', 'yma:101', 'Artist A', 'Under Your Spell', 0)
    const unknownArtist = recording('sc:7', 'sca:0', 'Artist A')
    const wrongServiceArtist = recording('ym:7', 'sca:101', 'Artist A')
    const unexplainedUploader = recording('sc:8', 'sca:202', 'Repost Channel')
    const ambiguousCredit = recording('sc:9', 'sca:202', 'Repost Channel', 'Artist A — Under Your Spell — Extra')
    const entries = [kai, jay, slowed, sameNameOtherArtist, sameArtistOtherDuration, unknownDuration,
      unknownArtist, wrongServiceArtist, unexplainedUploader, ambiguousCredit]
    expect(refs(freshSimilar([entries], [original], () => false, entries.length))).toEqual(refs(entries))
  })

  it('не склеивает два неподтверждённых перезалива, но не допускает зеркало в том же пакете', () => {
    const first = recording('sc:10', 'sca:202', 'Repost Channel', 'Artist A - Under Your Spell')
    const second = recording('sc:11', 'sca:303', 'Archive', 'Artist A – Under Your Spell')
    const original = recording('sc:1', 'sca:101', 'Artist A')
    const mirror = recording('yt:1', 'yta:101', 'Artist A')
    expect(refs(freshSimilar([[first, second]], [], () => false, 10))).toEqual([first.ref, second.ref])
    expect(refs(freshSimilar([[original], [mirror]], [], () => false, 10))).toEqual([original.ref])
  })

  it('недоступная или оценённая 👎 запись не блокирует доступное зеркало', () => {
    const queued = recording('sc:1', 'sca:101', 'Artist A', 'Under Your Spell', 211_000, false)
    const disliked = recording('yt:1', 'yta:101', 'Artist A')
    const mirror = recording('ym:1', 'yma:101', 'Artist A')
    expect(refs(freshSimilar([[queued, disliked, mirror]], [queued], (r) => r === disliked.ref, 10))).toEqual([mirror.ref])
  })
})

describe('autoplaySeeds', () => {
  it('последний трек и случайный из своей части очереди', () => {
    const q = [tr('a'), tr('b'), tr('x'), tr('y')]
    const out = autoplaySeeds(q, new Set(['x', 'y']), () => 0.99)
    expect(refs(out)).toEqual(['y', 'b'])
  })
  it('очередь из одного трека — он один', () => {
    expect(refs(autoplaySeeds([tr('a')], new Set()))).toEqual(['a'])
    expect(autoplaySeeds([], new Set())).toEqual([])
  })
  it('файлы с компьютера не сиды: у них нет похожих', () => {
    const local = (c: string) => tr('local:' + c.repeat(40))
    const q = [tr('a'), local('b'), tr('c'), local('d')]
    expect(refs(autoplaySeeds(q, new Set(), () => 0))).toEqual(['c', 'a'])
    expect(autoplaySeeds([local('b'), local('d')], new Set())).toEqual([])
  })
})


describe('граница обычного автоплея и режима темпа', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    dependencies.api.similarTracks.mockReset()
    dependencies.offline.pool.mockReset()
    dependencies.player.context = 'favorites'
    dependencies.player.fixedTempoActive = false
    dependencies.player.tracks = [tr('sc:seed')]
    dependencies.offline.on = false
  })

  it('обычная очередь получает похожее; после запуска Tempo запрос не начинается', async () => {
    dependencies.api.similarTracks.mockResolvedValue([tr('sc:related')])
    await autoplay['fill']()
    expect(dependencies.player.addToQueue).toHaveBeenCalledWith([tr('sc:related')], false, true)
    vi.clearAllMocks()
    dependencies.player.context = 'tempo:running'
    dependencies.player.fixedTempoActive = true
    await autoplay['fill']()
    expect(dependencies.api.similarTracks).not.toHaveBeenCalled()
    expect(dependencies.player.addToQueue).not.toHaveBeenCalled()
    // An exited or restored (inactive) tempo scope must not suppress normal autoplay.
    dependencies.player.fixedTempoActive = false
    await autoplay['fill']()
    expect(dependencies.player.addToQueue).toHaveBeenCalledTimes(1)
  })

  it('ответ старого сетевого подбора не дописывается в темп даже при том же последнем треке', async () => {
    let finish!: (tracks: Track[]) => void
    dependencies.api.similarTracks.mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
    const run = autoplay['fill']()
    dependencies.player.context = 'tempo:network'
    dependencies.player.fixedTempoActive = true
    finish([tr('sc:unverified')])
    await run
    expect(dependencies.player.addToQueue).not.toHaveBeenCalled()
  })

  it('ответ старого офлайн-подбора не дописывается в очередь темпа', async () => {
    let finish!: (tracks: Track[]) => void
    dependencies.offline.on = true
    dependencies.offline.pool.mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
    const run = autoplay['fill']()
    dependencies.player.context = 'tempo:local'
    dependencies.player.fixedTempoActive = true
    finish([tr('sc:unverified')])
    await run
    expect(dependencies.player.addToQueue).not.toHaveBeenCalled()
  })

  it.each([false,true])('новая сессия с тем же ref получает только свой подбор, офлайн=%s', async offline => {
    dependencies.offline.on = offline
    const source = offline ? dependencies.offline.pool : dependencies.api.similarTracks
    let finish!: (tracks: Track[]) => void
    source.mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
    const first = autoplay['fill']()
    dependencies.account.sessionGeneration += 2
    source.mockResolvedValueOnce([tr('sc:new')])
    await autoplay['fill']()
    finish([tr('sc:old')])
    await first
    expect(dependencies.player.addToQueue.mock.calls).toEqual([[[tr('sc:new')], false, true]])
  })

  it('замена очереди с тем же последним ref отменяет старый ответ', async () => {
    let finish!: (tracks: Track[]) => void
    dependencies.api.similarTracks.mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
    const pending = autoplay['fill']()
    dependencies.player.entryIds = [2]
    finish([tr('sc:old')])
    await pending
    expect(dependencies.player.addToQueue).not.toHaveBeenCalled()
  })
})

it('сидом служит только ручное вхождение, даже когда позже пришёл такой же ref', () => {
  const q = [tr('sc:x'),tr('sc:b'),tr('sc:x'),tr('sc:end')]
  expect(autoplaySeeds(q, new Set(), () => 0.9, new Set([0]), [2,1,0,3])).toEqual([q[3],q[1]])
})
