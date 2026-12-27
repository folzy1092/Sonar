import { beforeEach, describe, expect, it, vi } from 'vitest'
import { dropUpcoming } from './queue'

// Плеер подменён простым объектом с теми же методами очереди — проверяем логику волны, а не <audio>.
const player = vi.hoisted(() => ({
  context: null as string | null,
  tracks: [] as { ref: string; artist: string }[],
  order: [] as number[],
  entryIds: [] as number[],
  lastEntryId: 0,
  pos: 0,
  intentGeneration: 0,
  recommendationIntentGeneration: 0,
  shuffle: false,
  repeat: 'off',
  onQueueEnd: null as unknown,
  hook: null as null | ((t: unknown, ms: number, skipped: boolean, technical?: boolean) => void),
  command: vi.fn(),
  toggle: vi.fn(),
  onTrackEnd(cb: (t: unknown, ms: number, skipped: boolean, technical?: boolean) => void) {
    this.hook = cb
    return () => {}
  },
  async playList(tracks: { ref: string; artist: string }[], index: number, context: string) {
    this.intentGeneration++
    this.recommendationIntentGeneration++
    this.tracks = tracks.slice()
    this.entryIds = tracks.map(() => ++this.lastEntryId)
    this.order = tracks.map((_, i) => i)
    this.pos = index
    this.context = context
  },
  fixedTempoPlaying: 150,
  fixedTempoSeedRate: vi.fn(async (_ref: string) => 1),
  launchFixedTempo: vi.fn(async (seed: { ref: string; artist: string }, items: { ref: string; artist: string }[], scope: string) => {
    await player.playList([seed, ...items], 0, scope)
    return true
  }),
  endFixedTempo: vi.fn(),
  get upNext() { return this.order.slice(this.pos + 1).map(i => this.tracks[i]) },
  async addToQueue(tracks: { ref: string; artist: string }[], _next = false, auto = false, atTail = false) {
    this.intentGeneration++
    if (!auto && !atTail) this.recommendationIntentGeneration++
    const ids = this.entryIds.length === this.tracks.length ? this.entryIds.slice() : this.tracks.map(() => ++this.lastEntryId)
    for (const t of tracks) {
      this.tracks.push(t)
      ids.push(++this.lastEntryId)
      this.order.push(this.tracks.length - 1)
    }
    this.entryIds = ids
  },
  dropUpNext(keep: number, drop: (t: { ref: string; artist: string }, index: number) => boolean, byUser = true) {
    const rows = this.tracks.map((track, i) => ({ track, i, id: this.entryIds[i] }))
    const out = dropUpcoming(rows, this.order, this.pos, (row) => drop(row.track, row.i), keep)
    if (out.dropped.length && byUser) {
      this.intentGeneration++
      this.recommendationIntentGeneration++
    }
    this.tracks = out.tracks.map(row => row.track)
    this.entryIds = out.tracks.map(row => row.id)
    this.order = out.order
    return out.dropped.map(row => row.track)
  },
  get current() {
    return this.tracks[this.order[this.pos]] ?? null
  },
}))
const api = vi.hoisted(() => ({
  wavePortion: vi.fn(async (..._args: any[]): Promise<unknown> => []),
  cacheTracks: vi.fn(async (_tracks: unknown) => {}),
  dislikedRefs: vi.fn(async () => []),
  setSetting: vi.fn(async (..._args: unknown[]) => {}),
  waveFeedback: vi.fn(async (..._args: unknown[]) => {}),
}))

const selectedArtists = vi.hoisted(() => ({ selected: [] as {ref: string, name: string, source: string}[] }))
vi.mock('../lib/first-artists.svelte', () => ({firstArtists: selectedArtists}))

const telemetry = vi.hoisted(() => ({ mixServed: vi.fn(), mixEnded: vi.fn(), mixGeneration: Symbol() as symbol | null }))

vi.mock('../lib/telemetry.svelte', () => ({ telemetry }))
vi.mock('./player.svelte', () => ({ player }))
vi.mock('../lib/api', () => ({ api, errorText: (e: unknown) => String(e) }))
const toast = vi.hoisted(() => ({ show: vi.fn() }))
vi.mock('../lib/toast.svelte', () => ({ toast }))
vi.mock('../lib/library.svelte', () => ({ library: { isLiked: () => false } }))

vi.mock('./blend/analyze.svelte', () => ({
  blendAnalysis: {
    party: async () => {},
    peek: () => undefined,
    request: async (ref: string) => ({ ref, bpm: 150, bpmConf: 0.9, gridStable: true,
      bars: { energy: [0.7], low: [0.6], onsets: [0.5], mid: [0.5] } }),
  },
}))

const { wave } = await import('./my-wave.svelte')
const { fixedTempoWave } = await import('./blend/fixed-tempo-wave.svelte')
const { settings } = await import('../lib/settings.svelte')
const { offline } = await import('../lib/offline.svelte')

const tr = (ref: string) =>
  ({ ref, title: ref, artist: `art-${ref}`, artists: [], album: null, duration_ms: 200_000, cover_url: null, url: null, explicit: false, available: true, plays: null, tags: null }) as never
const batch = (prefix: string, n = 10) => Array.from({ length: n }, (_, i) => tr(`${prefix}${i}`))
const refs = () => player.order.map((i) => player.tracks[i].ref)
const flush = async () => {
  for (let i = 0; i < 10; i++) await Promise.resolve()
}
/** Как `player.next()`: сначала хук конца трека, потом позиция уходит дальше. */
function skip(ms = 5_000) {
  const t = player.current as never
  player.hook!(t, ms, true)
  player.pos++
}

beforeEach(async () => {
  selectedArtists.selected = []
  fixedTempoWave.stop()
  player.launchFixedTempo.mockClear()
  api.cacheTracks.mockClear()
  api.wavePortion.mockReset()
  api.waveFeedback.mockClear()
  toast.show.mockClear()
  telemetry.mixServed.mockClear()
  telemetry.mixEnded.mockClear()
  player.context = null
  settings.set('wave.mode', 'own')
  settings.set('wave.track_language', 'any')
  wave.init()
  vi.useRealTimers()
})

it('пополнение восстановленной очереди использует фактический порядок, не добавляет имеющийся ref и дубли порции', async () => {
  // A restored queue has real tracks/order but no in-memory Wave session.
  player.context = 'wave'
  player.tracks = [tr('upcoming'), tr('current'), tr('manual'), tr('manual')]
  player.order = [1, 0, 3, 2]
  player.pos = 0
  api.wavePortion.mockResolvedValueOnce([tr('upcoming'), tr('new'), tr('new')])
  await wave.more()
  expect(api.wavePortion.mock.calls[0][0]).toMatchObject({
    exclude: ['current', 'upcoming', 'manual'],
    repeat_history: ['current', 'upcoming', 'manual', 'manual'],
    served_artists: ['art-current', 'art-upcoming', 'art-manual', 'art-manual'],
  })
  expect(refs()).toEqual(['current', 'upcoming', 'manual', 'manual', 'new'])
})

it('ручная вставка во время запроса пересчитывает стык, старая порция не играет', async () => {
  let complete!: (result: unknown) => void
  api.wavePortion.mockResolvedValueOnce(batch('start', 3))
    .mockImplementationOnce(() => new Promise(resolve => { complete = resolve }))
    .mockResolvedValueOnce([tr('latest-manual'), tr('fresh')])
  await wave.start()
  const run = wave.more()
  await player.addToQueue([tr('latest-manual')])
  complete([tr('rejected'), tr('latest-manual')])
  await run
  expect(api.wavePortion.mock.calls[2][0]).toMatchObject({
    repeat_history: ['start0', 'start1', 'start2', 'latest-manual'],
  })
  expect(refs()).toEqual(['start0', 'start1', 'start2', 'latest-manual', 'fresh'])
})

it('последний явный выбор: подбираемый темп выигрывает у уже идущего Mix', async () => {
  await player.playList([tr('seed')], 0, 'playlist')
  let resolveMix!: (v: unknown) => void
  let resolveTempo!: () => void
  api.wavePortion.mockImplementationOnce(() => new Promise(r => { resolveMix = r }))
    .mockResolvedValueOnce([tr('tempo1')])
  api.cacheTracks.mockImplementationOnce(() => new Promise(r => { resolveTempo = r }))
  const old = wave.start()
  const current = fixedTempoWave.start(tr('seed'), 'Tempo')
  await old
  expect(wave.loading).toBe(false)
  resolveMix([tr('late-mix')])
  await flush()
  expect(refs()).toEqual(['seed'])
  resolveTempo()
  expect(await current).toBe('active')
  expect(refs()).toEqual(['seed', 'tempo1'])
})

it('последний явный выбор: Mix выигрывает у уже идущего подбора по темпу', async () => {
  await player.playList([tr('seed')], 0, 'playlist')
  let resolveMix!: (v: unknown) => void
  let resolveTempo!: () => void
  api.cacheTracks.mockImplementationOnce(() => new Promise(r => { resolveTempo = r }))
  api.wavePortion.mockImplementationOnce(() => new Promise(r => { resolveMix = r }))
  const old = fixedTempoWave.start(tr('seed'), 'Tempo')
  const current = wave.start()
  expect(await old).toBe('idle')
  expect(fixedTempoWave.status).toBe('idle')
  resolveTempo()
  await flush()
  expect(player.launchFixedTempo).not.toHaveBeenCalled()
  expect(refs()).toEqual(['seed'])
  resolveMix([tr('mix1')])
  await current
  expect(refs()).toEqual(['mix1'])
})

it('естественный конец трека не отменяет запрошенный Mix и не запускает вместо него обычный автоплей', async () => {
  await player.playList([tr('seed')], 0, 'playlist')
  settings.set('general.similar_autoplay', true)
  let release!: (result: unknown) => void
  api.wavePortion.mockImplementationOnce(() => new Promise(resolve => { release = resolve }))
  const requested = wave.start()
  // next(false) and its internal reset may change the playback generation, but not the user's recommendation intent.
  player.intentGeneration += 2
  const onEnd = player.onQueueEnd as (track: never) => boolean
  expect(onEnd(tr('seed'))).toBe(false)
  expect(api.wavePortion).toHaveBeenCalledTimes(1)
  release([tr('picked')])
  await requested
  expect(refs()).toEqual(['picked'])
})

it.each([true, false])('добор старого Tempo не отменяет явный Mix, Tempo отвечает первым: %s', async (tempoFirst) => {
  await player.playList([tr('seed')], 0, 'playlist')
  api.wavePortion.mockResolvedValueOnce([tr('tempo1')])
  expect(await fixedTempoWave.start(tr('seed'), 'Tempo')).toBe('active')
  let resolveRefill!: (v: unknown) => void
  let resolveMix!: (v: unknown) => void
  api.wavePortion.mockImplementationOnce(() => new Promise(resolve => { resolveRefill = resolve }))
    .mockImplementationOnce(() => new Promise(resolve => { resolveMix = resolve }))
  const refill = fixedTempoWave['refill'](fixedTempoWave['session']!)
  const mix = wave.start()
  if (tempoFirst) {
    resolveRefill([tr('tempo2')])
    await refill
    expect(refs()).toEqual(['seed', 'tempo1', 'tempo2'])
    resolveMix([tr('mix1')])
  } else {
    resolveMix([tr('mix1')])
    await mix
    resolveRefill([tr('tempo2')])
    await refill
  }
  await mix
  expect(refs()).toEqual(['mix1'])
  expect(player.context).toBe('wave')
})

it('поздний подбор по темпу не затирает ручную правку очереди при том же текущем треке', async () => {
  await player.playList([tr('seed')], 0, 'playlist')
  let resolve!: (v: unknown) => void
  api.wavePortion.mockImplementationOnce(() => new Promise(r => { resolve = r }))
  const tempo = fixedTempoWave.start(tr('seed'), 'Tempo')
  await flush()
  await player.addToQueue([tr('manual')])
  resolve([tr('stale')])
  expect(await tempo).toBe('unsafe')
  expect(fixedTempoWave.status).toBe('unsafe')
  expect(player.launchFixedTempo).not.toHaveBeenCalled()
  expect(refs()).toEqual(['seed', 'manual'])
  expect(player.context).toBe('playlist')
})

describe('Sonar Mix: серия ранних пропусков', () => {
  it('передаёт в обычный Mix оба выбранных профиля без вымышленных лайков', async () => {
    selectedArtists.selected = [{ref: 'sca:1', name: 'One', source: 'sc'}, {ref: 'yma:2', name: 'Two', source: 'ym'}]
    api.wavePortion.mockResolvedValueOnce(batch('start', 4))
    await wave.start()
    expect(api.wavePortion.mock.calls[0][0].starter_artists).toEqual(selectedArtists.selected)
    expect(api.waveFeedback).not.toHaveBeenCalled()
  })

  it('два ранних пропуска пересобирают «Далее»: ближайший остаётся, остальное — новая порция', async () => {
    api.wavePortion.mockResolvedValueOnce(batch('a')).mockResolvedValueOnce(batch('b', 6))
    await wave.start()
    skip()
    skip()
    await flush()
    // играет a2, ближайший a3 остался, a4…a9 заменены
    expect(player.current).toMatchObject({ ref: 'a2' })
    expect(refs()).toEqual(['a0', 'a1', 'a2', 'a3', 'b0', 'b1', 'b2', 'b3', 'b4', 'b5'])
    // в новый запрос ушли только реально выданные: убранные вернулись в пул
    const req = api.wavePortion.mock.calls[1][0]
    expect(req.exclude.sort()).toEqual(['a0', 'a1', 'a2', 'a3'])
    expect(req.served_artists).toEqual(['art-a0', 'art-a1', 'art-a2', 'art-a3'])
  })

  it('пропуск, дослушал, пропуск — очередь не трогаем', async () => {
    api.wavePortion.mockResolvedValue(batch('a'))
    await wave.start()
    skip()
    player.hook!(player.current as never, 200_000, false)
    player.pos++
    skip()
    await flush()
    expect(refs()).toHaveLength(10)
    expect(api.wavePortion).toHaveBeenCalledTimes(1)
  })

  it('не дописывает старую порцию, когда язык сменили и вернули в том же такте', async () => {
    let late!: (v: unknown) => void
    api.wavePortion
      .mockResolvedValueOnce(batch('a'))
      .mockImplementationOnce(() => new Promise((resolve) => (late = resolve)))
      .mockResolvedValueOnce(batch('new', 2))
    await wave.start()
    const stale = wave.more()
    settings.set('wave.track_language', 'en')
    settings.set('wave.track_language', 'any')
    late(batch('stale', 2))
    await stale
    expect(refs()).toEqual(batch('a').map((track) => (track as { ref: string }).ref))
    await wave.more()
    expect(refs().slice(-2)).toEqual(['new0', 'new1'])
  })

  it('порция, запрошенная до пересборки, выбрасывается — не дописывается в очередь', async () => {
    let late!: (v: unknown) => void
    api.wavePortion
      .mockResolvedValueOnce(batch('a'))
      .mockImplementationOnce(() => new Promise((r) => (late = r)))
      .mockResolvedValueOnce(batch('c', 3))
    await wave.start()
    const stale = wave.more() // запрос ушёл, ответа ещё нет
    skip()
    skip()
    await flush()
    late(batch('s', 4)) // ответ на старый запрос приходит уже после пересборки
    await stale
    await flush()
    const all = refs()
    expect(all.some((r) => r.startsWith('s'))).toBe(false)
    expect(all.slice(-3)).toEqual(['c0', 'c1', 'c2'])
    expect(api.wavePortion).toHaveBeenCalledTimes(3)
  })

  it('защита: вторая серия в течение минуты очередь не пересобирает', async () => {
    api.wavePortion.mockResolvedValueOnce(batch('a', 14)).mockResolvedValue(batch('b', 2))
    await wave.start()
    skip()
    skip()
    await flush()
    expect(api.wavePortion).toHaveBeenCalledTimes(2)
    const before = refs()
    skip()
    skip()
    await flush()
    expect(api.wavePortion).toHaveBeenCalledTimes(2)
    expect(refs().length).toBeGreaterThanOrEqual(before.length)
  })

  it('пересборка удаляет выданную строку, оставляя вручную поставленную строку с тем же ref', async () => {
    api.wavePortion.mockResolvedValueOnce(batch('a', 8)).mockResolvedValueOnce(batch('more', 2))
    await wave.start()
    const generated = player.entryIds[5]
    await player.addToQueue([tr('a5')])
    const manual = player.entryIds.at(-1)!
    const intent = player.recommendationIntentGeneration
    skip()
    skip()
    await flush()
    expect(player.entryIds).not.toContain(generated)
    expect(player.entryIds).toContain(manual)
    expect(player.recommendationIntentGeneration).toBe(intent)
    expect(refs()).toEqual(['a0', 'a1', 'a2', 'a3', 'a5', 'more0', 'more1'])
    expect(api.wavePortion.mock.calls[1][0].repeat_history).toEqual(['a0', 'a1', 'a2', 'a3', 'a5'])
  })

  it('чужие или восстановленные строки не считаются результатом текущего подбора даже при совпадающем ref', async () => {
    api.wavePortion.mockResolvedValueOnce(batch('a', 8))
    await wave.start()
    // Restore creates fresh queue row IDs. Previous session refs are insufficient permission to erase a row.
    await player.playList(batch('a', 8), 0, 'wave')
    const restored = player.entryIds.slice()
    skip()
    skip()
    await flush()
    expect(player.entryIds).toEqual(restored)
    expect(refs()).toHaveLength(8)
    expect(api.wavePortion).toHaveBeenCalledTimes(1)
  })

  it('перестройка, запланированная старой сессией, не убирает строки нового Mix из кэша', async () => {
    api.wavePortion.mockResolvedValueOnce(batch('old', 8)).mockResolvedValueOnce(batch('new', 8))
    await wave.start()
    await wave.prefetch(true)
    skip()
    skip()
    await wave.start()
    await flush()
    expect(refs()).toEqual(['new0', 'new1', 'new2', 'new3', 'new4', 'new5', 'new6', 'new7'])
    expect(api.wavePortion).toHaveBeenCalledTimes(2)
  })

  it('перестройка старой сессии не отменяет новый Mix, пока тот ждет ответа', async () => {
    let finish!: (result: unknown) => void
    api.wavePortion.mockResolvedValueOnce(batch('old', 8))
      .mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
    await wave.start()
    skip()
    skip()
    const next = wave.start()
    await flush()
    expect(refs()).toEqual(['old0', 'old1', 'old2', 'old3'])
    finish(batch('new', 3))
    await next
    expect(refs()).toEqual(['new0', 'new1', 'new2'])
    expect(api.wavePortion).toHaveBeenCalledTimes(2)
  })

  it('свои «В очередь» (не из волны) пересборка не убирает', async () => {
    api.wavePortion.mockResolvedValueOnce(batch('a')).mockResolvedValueOnce(batch('b', 2))
    await wave.start()
    await player.addToQueue([tr('mine')])
    skip()
    skip()
    await flush()
    expect(refs()).toContain('mine')
  })
})

describe('Sonar Mix: история повторов исполнителей (docs/WAVE_ARTIST_REPEATS.md)', () => {
  // Rust берёт окно повторов из хвоста `exclude`: это выданные треки сессии в порядке очереди, по одному на трек
  it('exclude — порядок очереди через стык пачек, с пропущенными, без двойного учёта и без убранных пересборкой', async () => {
    api.wavePortion.mockResolvedValueOnce(batch('a', 4)).mockResolvedValueOnce(batch('b', 3)).mockResolvedValueOnce(batch('c', 3))
    await wave.start()
    await wave.more()
    // пропуск — трек прозвучал, он остаётся в истории
    skip()
    // идущий запрос не ставит второй: предзагрузка учитывается один раз
    await Promise.all([wave.more(), wave.more()])
    const req = api.wavePortion.mock.calls[2][0]
    expect(req.exclude).toEqual(['a0', 'a1', 'a2', 'a3', 'b0', 'b1', 'b2'])
    expect(api.wavePortion).toHaveBeenCalledTimes(3)
    expect(refs()).toEqual([...req.exclude, 'c0', 'c1', 'c2'])
  })

  it('пересборка «Далее» убирает из истории только незвучавшие, порядок остальных — как в очереди', async () => {
    api.wavePortion.mockResolvedValueOnce(batch('a')).mockResolvedValueOnce(batch('b', 2))
    await wave.start()
    skip()
    skip()
    await flush()
    expect(api.wavePortion.mock.calls[1][0].exclude).toEqual(['a0', 'a1', 'a2', 'a3'])
    expect(refs()).toEqual(['a0', 'a1', 'a2', 'a3', 'b0', 'b1'])
  })

  it('волна по треку: сид первым и в истории, повторный старт — история заново', async () => {
    api.wavePortion.mockResolvedValueOnce(batch('a', 3)).mockResolvedValueOnce(batch('b', 2)).mockResolvedValueOnce(batch('c', 3)).mockResolvedValueOnce(batch('d', 2))
    await wave.start(tr('seed'))
    await wave.more()
    expect(api.wavePortion.mock.calls[1][0].exclude).toEqual(['seed', 'a0', 'a1', 'a2'])
    await wave.start()
    await wave.more()
    expect(api.wavePortion.mock.calls[3][0].exclude).toEqual(['c0', 'c1', 'c2'])
  })
})

describe('Sonar Mix: журнал исходов (wave_events)', () => {
  it('порции одной сессии идут под одним id, исход каждого трека уходит в журнал с оценкой', async () => {
    api.wavePortion.mockResolvedValueOnce(batch('a')).mockResolvedValueOnce(batch('b', 3))
    await wave.start()
    const sid = api.wavePortion.mock.calls[0][0].session_id
    expect(sid).toBeTruthy()
    // a0 дослушан, a1 пропущен на 5-й секунде
    player.hook!(player.current as never, 200_000, false)
    player.pos++
    skip()
    const end = (ref: string) => api.waveFeedback.mock.calls.find((c) => c[0] === 'end' && (c[1] as { ref: string }).ref === ref)
    expect(end('a0')).toEqual(['end', expect.objectContaining({ ref: 'a0' }), 200_000, { sessionId: sid, reward: 1 }])
    expect(end('a1')).toEqual(['end', expect.objectContaining({ ref: 'a1' }), 5_000, { sessionId: sid, reward: -1 }])
    // ранний пропуск пишется и в `skips`, как раньше
    expect(api.waveFeedback.mock.calls.some((c) => c[0] === 'skip' && (c[1] as { ref: string }).ref === 'a1')).toBe(true)
    await wave.more()
    expect(api.wavePortion.mock.calls[1][0].session_id).toBe(sid)
  })

  it('порция, подобранная заранее для главной, играет под своим id', async () => {
    api.wavePortion.mockResolvedValueOnce(batch('p'))
    await wave.prefetch(true)
    const sid = api.wavePortion.mock.calls[0][0].session_id
    await wave.start() // берёт готовую порцию — второго запроса нет
    expect(api.wavePortion).toHaveBeenCalledTimes(1)
    player.hook!(player.current as never, 200_000, false)
    expect(api.waveFeedback).toHaveBeenCalledWith('end', expect.objectContaining({ ref: 'p0' }), 200_000, { sessionId: sid, reward: 1 })
  })

  it('новый запуск волны — новая сессия', async () => {
    api.wavePortion.mockResolvedValue(batch('a'))
    await wave.start()
    await wave.start(tr('seed'))
    const [first, second] = api.wavePortion.mock.calls.map((c) => c[0].session_id)
    expect(first).toBeTruthy()
    expect(second).toBeTruthy()
    expect(second).not.toBe(first)
  })
})

describe('Sonar Mix: пропущенное уходит в минус следующей порции', () => {
  it('пропущенные треки сессии едут в запросе (теги — в минус), дослушанный пропущенный уходит из списка', async () => {
    api.wavePortion.mockResolvedValueOnce(batch('a', 12)).mockResolvedValueOnce(batch('b', 2))
    await wave.start()
    skip() // a0 — ранний пропуск
    // a1 — слушали четверть трека: мягкий минус, тоже в списке пропущенного
    player.hook!(player.current as never, 60_000, true)
    player.pos++
    // a2 — дослушан: в минус не попадает
    player.hook!(player.current as never, 200_000, false)
    player.pos++
    await wave.more()
    const req = api.wavePortion.mock.calls[1][0]
    expect(req.skipped_tracks.map((t: { ref: string }) => t.ref)).toEqual(['a0', 'a1'])
    expect(req.session.map((t: { ref: string }) => t.ref)).toEqual(['a2'])
  })

  it('трек, пропущенный раньше и потом дослушанный, из минуса уходит', async () => {
    api.wavePortion.mockResolvedValueOnce(batch('a', 12)).mockResolvedValueOnce(batch('b', 2))
    await wave.start()
    const first = player.current as never
    skip()
    player.hook!(first, 200_000, false) // тот же трек потом дослушали
    await wave.more()
    expect(api.wavePortion.mock.calls[1][0].skipped_tracks).toEqual([])
  })
})

describe('Sonar Mix: режим из быстрого окна', () => {
  it('setMode с play — волна сразу играет', async () => {
    api.wavePortion.mockResolvedValue(batch('m'))
    await wave.setMode('sad', true)
    expect(player.context).toBe('wave')
    expect(refs()[0]).toBe('m0')
  })
  it('setMode без play, волна не играет — только подбирается порция', async () => {
    api.wavePortion.mockResolvedValue(batch('p'))
    await wave.setMode('calm')
    expect(player.context).toBeNull()
    expect(api.wavePortion).toHaveBeenCalledTimes(1)
  })
})

describe('Sonar Mix: суточная сводка (privacy.improve_mix)', () => {
  it('пересборка после полуночи не вычитает вчерашние выдачи из сегодняшней порции', async () => {
    vi.useFakeTimers()
    try {
      vi.setSystemTime(new Date(2026, 11, 23, 23, 59))
      api.wavePortion.mockResolvedValueOnce(batch('a')).mockResolvedValueOnce(batch('b', 4))
      await wave.prefetch(true)
      expect(telemetry.mixServed).not.toHaveBeenCalled()
      await wave.start()
      expect(telemetry.mixServed).toHaveBeenCalledTimes(10)
      vi.setSystemTime(new Date(2026, 11, 24, 0, 1))
      telemetry.mixServed.mockClear()
      await wave.more()
      skip()
      skip()
      await flush()
      const net = telemetry.mixServed.mock.calls.reduce((n, [, delta]) => n + (delta ?? 1), 0)
      // Четыре новые строки удалены, шесть вчерашних нельзя вычитать повторно.
      expect(net).toBe(0)
      expect(telemetry.mixServed.mock.calls.map(c => c[2])).toEqual(Array(8).fill('2026-12-24'))
      expect(telemetry.mixEnded).toHaveBeenCalledTimes(2)
    } finally { vi.useRealTimers() }
  })

  it('ручная копия того же трека, повтор и восстановленный список не создают новых исходов выдачи', async () => {
    api.wavePortion.mockResolvedValueOnce(batch('a'))
    await wave.start()
    const first = player.current!
    player.hook!(first, 10_000, true)
    player.hook!(first, 200_000, false)
    await player.addToQueue([first])
    player.pos = player.order.length - 1
    player.hook!(first, 200_000, false)
    await player.playList([first], 0, 'wave')
    player.hook!(first, 200_000, false)
    expect(telemetry.mixEnded).toHaveBeenCalledTimes(1)
  })

  it('выключение и повторное включение сбора не связывает старую выдачу с новой сводкой', async () => {
    api.wavePortion.mockResolvedValueOnce(batch('a'))
    await wave.start()
    telemetry.mixGeneration = Symbol()
    skip()
    skip()
    await flush()
    expect(telemetry.mixEnded).not.toHaveBeenCalled()
    expect(telemetry.mixServed.mock.calls.filter((c) => c[1] === -1)).toHaveLength(0)
  })

  it('сбой не становится оценкой вкуса или ручным пропуском', async () => {
    api.wavePortion.mockResolvedValueOnce(batch('a'))
    await wave.start()
    player.hook!(player.current!, 4_000, true, true)
    expect(telemetry.mixEnded).not.toHaveBeenCalled()
    expect(api.waveFeedback).not.toHaveBeenCalled()
  })

  it('исход сохраняет режим выдачи при смене настройки', async () => {
    api.wavePortion.mockResolvedValueOnce(batch('a'))
    await wave.start()
    settings.set('wave.mode', 'calm')
    skip()
    expect(telemetry.mixEnded).toHaveBeenCalledWith(expect.objectContaining({ mode: 'own' }))
  })

  it('выданные треки считаются по режиму, убранные при пересборке — вычитаются', async () => {
    api.wavePortion.mockResolvedValueOnce(batch('a')).mockResolvedValueOnce(batch('b', 6))
    await wave.start()
    expect(telemetry.mixServed).toHaveBeenCalledTimes(10)
    expect(telemetry.mixServed.mock.calls.every((c) => c[0] === 'own' && c[1] === 1)).toBe(true)
    skip()
    skip()
    await flush()
    const back = telemetry.mixServed.mock.calls.filter((c) => c[1] === -1)
    expect(back).toHaveLength(6)
  })

  it('исход трека уходит в сводку без названия и ссылки: режим, секунды, темп и тон из анализа', async () => {
    api.wavePortion.mockResolvedValue(batch('a'))
    await wave.start()
    ;(player as unknown as { blendAnalysisOf: unknown }).blendAnalysisOf = (ref: string) => (ref === 'a0' ? { bpm: 128, key: 21 } : null)
    skip(4_000)
    expect(telemetry.mixEnded).toHaveBeenLastCalledWith({
      mode: 'own',
      ref: 'a0',
      listenedMs: 4_000,
      durationMs: 200_000,
      skipped: true,
      bpm: 128,
      key: 21,
      genre: null,
    })
    player.hook!(player.current as never, 200_000, false)
    // анализа нет — темп и тон null, а не 0
    expect(telemetry.mixEnded).toHaveBeenLastCalledWith(expect.objectContaining({ ref: 'a1', skipped: false, bpm: null, key: null }))
  })

  it('«волна по треку» — своим режимом seed', async () => {
    api.wavePortion.mockResolvedValue(batch('a'))
    await wave.start(tr('seed1'))
    expect(telemetry.mixServed).toHaveBeenCalledWith('seed', 1, expect.any(String))
    skip()
    expect(telemetry.mixEnded).toHaveBeenLastCalledWith(expect.objectContaining({ mode: 'seed' }))
  })
})

describe('Sonar Mix: только последний выбор заменяет очередь', () => {
  it('поздний холодный старт не перебивает волну по выбранному треку', async () => {
    let finish!: (v: never[]) => void
    selectedArtists.selected = [{ ref: 'sca:1', name: 'Artist', source: 'sc' }]
    api.wavePortion.mockImplementationOnce(() => new Promise<never[]>(resolve => { finish = resolve }))
    const cold = wave.start()
    api.wavePortion.mockResolvedValueOnce(batch('neighbor', 5))
    await wave.start(tr('chosen'))
    finish(batch('old', 4))
    await cold
    expect(refs()).toEqual(['chosen', 'neighbor0', 'neighbor1', 'neighbor2', 'neighbor3', 'neighbor4'])
    expect(telemetry.mixServed.mock.calls.every(c => c[0] === 'seed')).toBe(true)
  })

  it('опоздавшая ошибка не гасит загрузку и не показывает ошибку вместо новой волны', async () => {
    let fail!: (e: Error) => void, finish!: (v: never[]) => void
    api.wavePortion.mockImplementationOnce(() => new Promise((_, reject) => { fail = reject }))
    const old = wave.start(tr('old'))
    api.wavePortion.mockImplementationOnce(() => new Promise<never[]>(resolve => { finish = resolve }))
    const latest = wave.start(tr('latest'))
    fail(new Error('old response'))
    await old
    expect(wave.loading).toBe(true)
    expect(wave.error).toBeNull()
    finish([])
    await latest
    expect(wave.loading).toBe(false)
    expect(refs()[0]).toBe('latest')
  })

  it('выбор из плейлиста отменяет ещё не готовую волну', async () => {
    let finish!: (v: never[]) => void
    api.wavePortion.mockImplementationOnce(() => new Promise<never[]>(resolve => { finish = resolve }))
    const stale = wave.start(tr('wave-seed'))
    await player.playList([tr('mine')], 0, 'playlist:mine')
    finish(batch('stale'))
    await stale
    expect(refs()).toEqual(['mine'])
    expect(player.context).toBe('playlist:mine')
  })
})

it('переход в офлайн при подборе не заменяет локальную очередь сетевыми треками', async () => {
  let finish!: (v: never[]) => void
  selectedArtists.selected = [{ ref: 'sca:1', name: 'Artist', source: 'sc' }]
  await player.playList([tr('local')], 0, 'local')
  api.wavePortion.mockImplementationOnce(() => new Promise<never[]>(resolve => { finish = resolve }))
  const stale = wave.start()
  try {
    offline.on = true
    finish(batch('network-only', 4))
    await stale
    expect(refs()).toEqual(['local'])
    await wave.more()
    expect(api.wavePortion).toHaveBeenCalledTimes(1)
  } finally { offline.on = false }
})

it('кнопка «Играть» волны: пауза идёт через player.command, чтобы режим клипа успел забрать команду', async () => {
  api.wavePortion.mockResolvedValueOnce(batch('w'))
  await wave.start()
  player.command.mockClear()
  player.toggle.mockClear()
  wave.toggle()
  expect(player.command).toHaveBeenCalledWith('toggle')
  expect(player.toggle).not.toHaveBeenCalled()
})

describe('Sonar Mix: старт не гаснет молча', () => {
  it('настройки волны сменились во время старта — старт перезапущен с новыми, loading не падает', async () => {
    let finish!: (v: never[]) => void
    api.wavePortion.mockImplementationOnce(() => new Promise<never[]>(resolve => { finish = resolve }))
    const run = wave.start()
    const loadingStates: boolean[] = []
    settings.set('wave.track_language', 'en')
    api.wavePortion.mockImplementationOnce(async () => {
      loadingStates.push(wave.loading)
      return batch('fresh', 3)
    })
    finish(batch('stale', 3))
    await run
    expect(api.wavePortion).toHaveBeenCalledTimes(2)
    expect(api.wavePortion.mock.calls[0][0].track_language).toBe('any')
    expect(api.wavePortion.mock.calls[1][0].track_language).toBe('en')
    expect(loadingStates).toEqual([true])
    expect(refs()).toEqual(['fresh0', 'fresh1', 'fresh2'])
    expect(wave.loading).toBe(false)
  })

  it('режим сменили во время старта — перезапуск идёт один раз, без цикла', async () => {
    let finish!: (v: never[]) => void
    api.wavePortion.mockImplementationOnce(() => new Promise<never[]>(resolve => { finish = resolve }))
    const run = wave.start()
    await wave.setMode('calm')
    api.wavePortion.mockResolvedValueOnce(batch('calm', 2))
    finish(batch('stale', 2))
    await run
    expect(api.wavePortion).toHaveBeenCalledTimes(2)
    expect(api.wavePortion.mock.calls[1][0].mode).toBe('calm')
    expect(refs()).toEqual(['calm0', 'calm1'])
    settings.set('wave.mode', 'own')
  })

  it('настройки меняются на каждом ответе — не больше 3 перезапусков, потом тост и loading гаснет', async () => {
    await player.playList([tr('local')], 0, 'local')
    let calls = 0
    api.wavePortion.mockImplementation(async () => {
      calls++
      settings.set('wave.track_language', calls % 2 ? 'en' : 'ru')
      return batch(`r${calls}-`, 2)
    })
    try {
      await wave.start()
      expect(api.wavePortion).toHaveBeenCalledTimes(1 + 3)
      expect(toast.show).toHaveBeenCalledWith('Сейчас режим не включился. Попробуй ещё раз.')
      expect(wave.loading).toBe(false)
      expect(refs()).toEqual(['local'])
    } finally { settings.set('wave.track_language', 'any') }
  })

  it('новый start() во время старого — старый молчит и не перезапускается', async () => {
    let finish!: (v: never[]) => void
    api.wavePortion.mockImplementationOnce(() => new Promise<never[]>(resolve => { finish = resolve }))
    const old = wave.start()
    settings.set('wave.track_language', 'ru')
    api.wavePortion.mockResolvedValueOnce(batch('newest', 2))
    await wave.start()
    finish(batch('stale', 2))
    await old
    expect(api.wavePortion).toHaveBeenCalledTimes(2)
    expect(refs()).toEqual(['newest0', 'newest1'])
    expect(toast.show).not.toHaveBeenCalled()
    expect(wave.loading).toBe(false)
    settings.set('wave.track_language', 'any')
  })

  it('офлайн: нажатие на Mix говорит, что сети нет', async () => {
    offline.on = true
    try {
      await wave.start()
      expect(toast.show).toHaveBeenCalledWith('Нет доступа к сети: включён офлайн-режим')
      expect(api.wavePortion).not.toHaveBeenCalled()
    } finally { offline.on = false }
  })

  it('ушли в офлайн, пока грузился старт, — тост, а не тишина', async () => {
    let finish!: (v: never[]) => void
    api.wavePortion.mockImplementationOnce(() => new Promise<never[]>(resolve => { finish = resolve }))
    const run = wave.start()
    try {
      offline.on = true
      finish(batch('late', 2))
      await run
      expect(toast.show).toHaveBeenCalledWith('Нет доступа к сети: включён офлайн-режим')
      expect(wave.loading).toBe(false)
    } finally { offline.on = false }
  })
})


it('у порции Mix в приватном сеансе нет идентификатора для журнала выдачи', async () => {
  const { privateSession } = await import('../lib/private-session.svelte')
  await player.playList([tr('old')], 0, 'playlist')
  api.wavePortion.mockResolvedValueOnce(batch('private', 4))
  privateSession.set(true)
  try {
    await wave.start(tr('song'))
    expect(api.wavePortion.mock.calls[0][0].session_id).toBeUndefined()
    expect(refs()[0]).toBe('song')
  } finally { privateSession.set(false) }
})

it('команда Mix с пульта утратила право во время ожидания и не трогает очередь', async () => {
  await player.playList([tr('mine')], 0, 'playlist')
  let release!: (result: unknown) => void
  let allowed = true
  api.wavePortion.mockImplementationOnce(() => new Promise(resolve => { release = resolve }))
  const requested = wave.startFromRemote(() => allowed)
  allowed = false
  release([tr('remote')])
  await requested
  expect(refs()).toEqual(['mine'])
  expect(wave.loading).toBe(false)
  expect(api.wavePortion).toHaveBeenCalledTimes(1)
})

describe('K04, K05 и MIX-03 · управление будущими рекомендациями', () => {
  it('смена настроения сохраняет текущее вхождение и ручную вставку, устаревшая выдача отбрасывается', async () => {
    api.wavePortion.mockResolvedValueOnce(batch('mood', 6))
    await wave.start()
    const id = player.entryIds[0]
    await player.addToQueue([tr('manual')])
    let finish!: (rows: never[]) => void
    api.wavePortion.mockImplementationOnce(() => new Promise<never[]>(resolve => { finish = resolve }))
    const pending = wave.more()
    api.wavePortion.mockResolvedValueOnce(batch('calm', 4))
    const switching = wave.setMode('calm', true)
    finish(batch('old', 4))
    await Promise.all([switching, pending])
    expect(player.entryIds[0]).toBe(id)
    expect(refs()).toEqual(['mood0','manual','calm0','calm1','calm2','calm3'])
    expect(api.wavePortion.mock.calls.at(-1)?.[0].mode).toBe('calm')
  })

  it('меньше такого убирает соавтора и дубли других сервисов, отмена возвращает только рекомендации', async () => {
    const row = (ref: string, artist: string, title = ref) => Object.assign({}, tr(ref) as object, {artist,title}) as never
    const pick = row('sc:a','Guest')
    api.wavePortion.mockResolvedValueOnce([pick, row('ym:b','GUEST'), row('yt:c','Host','Song (feat. Guest)'), ...batch('ok',4)])
    await wave.start()
    await player.addToQueue([row('manual','Guest')])
    api.wavePortion.mockResolvedValueOnce([row('sc:x','Guest'),row('ym:y','New')])
    wave.lessLike(pick)
    await flush()
    expect(refs()).toEqual(['sc:a','ok0','ok1','ok2','ok3','manual','ym:y'])
    expect(api.wavePortion.mock.calls.at(-1)?.[0].paused_artists).toContain('guest')
    const undo = toast.show.mock.calls.find(call => call[2]?.run)?.[2]
    undo.run()
    expect(refs().slice(-2)).toEqual(['ym:b','yt:c'])
    expect(wave.canReduce(pick)).toBe(true)
    expect(api.waveFeedback).not.toHaveBeenCalled()
  })

  it('отмена из предыдущего микса не меняет новую очередь', async () => {
    api.wavePortion.mockResolvedValueOnce(batch('old',5)).mockResolvedValueOnce(batch('extra',4))
    await wave.start()
    wave.lessLike(player.current as never)
    await flush()
    const undo = toast.show.mock.calls.find(call => call[2]?.run)?.[2]
    api.wavePortion.mockResolvedValueOnce(batch('new',5))
    await wave.start()
    const before = refs()
    undo.run()
    expect(refs()).toEqual(before)
  })

  it('дефицит новых имён и фильтр сервиса действуют только на текущую выдачу', async () => {
    api.wavePortion.mockResolvedValueOnce([Object.assign({}, tr('sc:1') as object, {wave_discovery_short:true}),...batch('sc:b',5)])
    await wave.start()
    expect(wave.discoveryShort).toBe(true)
    api.wavePortion.mockResolvedValueOnce([...batch('yt:',5),tr('sc:foreign')])
    try {
      wave.setSource('yt')
      await flush()
      expect(api.wavePortion.mock.calls.at(-1)?.[0].source).toBe('yt')
      expect(refs()).toEqual(['sc:1','yt:0','yt:1','yt:2','yt:3','yt:4'])
      expect(wave.discoveryShort).toBe(false)
    } finally {
      player.context = null
      api.wavePortion.mockResolvedValueOnce([])
      wave.setSource(null)
      await flush()
    }
  })
})
