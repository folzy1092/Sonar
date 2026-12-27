import { beforeEach, expect, it, vi } from 'vitest'

const deps = vi.hoisted(() => ({
  account: { user: { id: 'owner' }, signedIn: true, sessionGeneration: 0 },
  player: {
    entryIds: [10, 11], pos: 0,
    context: 'favorites',
    recommendationIntentGeneration: 0, pauseGeneration: 0,
    current: { ref: 'seed' },
    order: [0, 1],
    upNext: [{ ref: 'old' }],
    fixedTempoPlaying: 150,
    launchFixedTempo: vi.fn(async (_seed: unknown, _next: unknown[], _sc: string, _title: string, _target?: unknown, _prepared?: unknown) => true),
    endFixedTempo: vi.fn(),
    addToQueue: vi.fn(),
  },
  cache: new Map<string, unknown>(),
  warm: vi.fn(async (_refs: string[], _current: () => boolean) => {}),
  analysis: vi.fn(async (ref: string, _priority?: string) => ({ ref, bpm: 150, bpmConf: 0.9, gridStable: true,
    bars: { energy: [0.7], low: [0.6], onsets: [0.5], mid: [0.5] } })),
  api: { streamUrl: vi.fn(async () => ({ kind: 'file' })), cacheTracks: vi.fn(async (_item: unknown) => {}) },
  candidates: vi.fn(async (_seed: unknown, _exclude: string[], _sid: string) => [{ ref: 'a' }, { ref: 'b' }]),
  offline: { on: false, allows: (_t: unknown) => true },
}))
vi.mock('../player.svelte', () => ({ player: deps.player }))
vi.mock('../my-wave.svelte', () => ({ wave: { seedCandidates: deps.candidates } }))
vi.mock('./analyze.svelte', () => ({ blendAnalysis: { request: deps.analysis, peek: (ref: string) => deps.cache.get(ref), party: deps.warm, failure: () => undefined } }))
vi.mock('../../lib/offline.svelte', () => ({ offline: deps.offline }))
vi.mock('../../lib/account.svelte', () => ({ account: deps.account }))
vi.mock('../../lib/api', () => ({ api: deps.api }))

const { fixedTempoWave } = await import('./fixed-tempo-wave.svelte')
const seed = { ref: 'seed' } as never

beforeEach(() => {
  fixedTempoWave.stop()
  deps.player.entryIds = [10, 11]
  deps.account.sessionGeneration = 0
  deps.offline.on = false
  deps.player.context = 'favorites'
  deps.player.recommendationIntentGeneration = 0
  deps.player.current.ref = 'seed'
  deps.player.order = [0, 1]
  deps.player.upNext = [{ ref: 'old' }]
  deps.cache.clear()
  vi.clearAllMocks()
  deps.player.launchFixedTempo.mockImplementation(async (_seed, items, scope) => {
    deps.player.context = scope
    deps.player.upNext = items as { ref: string }[]
    return true
  })
})

it('launches with only verified candidates; leaving clears the indicator', async () => {
  expect(await fixedTempoWave.start(seed, 'Tempo')).toBe('active')
  expect(deps.player.launchFixedTempo).toHaveBeenCalledWith(
    seed, [{ ref: 'a' }, { ref: 'b' }], expect.stringMatching(/^tempo:/), 'Tempo', expect.objectContaining({ bpm: 150 }), undefined)
  expect(fixedTempoWave.bpm).toBe(150)
  fixedTempoWave.stop()
  expect(deps.player.endFixedTempo).toHaveBeenCalledTimes(1)
  expect(fixedTempoWave.bpm).toBeNull()
})

it('preserves the original queue on no matches and does not request anything when offline', async () => {
  deps.candidates.mockResolvedValueOnce([])
  expect(await fixedTempoWave.start(seed, 'Tempo')).toBe('no-matches')
  expect(deps.player.launchFixedTempo).not.toHaveBeenCalled()
  expect(deps.player.upNext).toEqual([{ ref: 'old' }])
  deps.offline.on = true
  expect(await fixedTempoWave.start(seed, 'Tempo')).toBe('offline')
  expect(deps.candidates).toHaveBeenCalledTimes(1)
})

it('keeps going when autoplay appends tracks to the queue during the search', async () => {
  deps.candidates.mockImplementationOnce(async () => {
    deps.player.order = [0, 1, 2]
    return [{ ref: 'a' }]
  })
  expect(await fixedTempoWave.start(seed, 'Tempo')).toBe('active')
  expect(fixedTempoWave.status).toBe('active')
  expect(deps.player.launchFixedTempo).toHaveBeenCalledTimes(1)
})

it('reports a cancel (not a silent idle) when the current track changes during the search', async () => {
  deps.candidates.mockImplementationOnce(async () => {
    deps.player.current.ref = 'next'
    return [{ ref: 'a' }]
  })
  expect(await fixedTempoWave.start(seed, 'Tempo')).toBe('changed')
  expect(fixedTempoWave.status).toBe('changed')
  expect(deps.player.launchFixedTempo).not.toHaveBeenCalled()
})

it('reports a cancel when the context changes during the search', async () => {
  deps.candidates.mockImplementationOnce(async () => {
    deps.player.context = 'playlist:1'
    return [{ ref: 'a' }]
  })
  expect(await fixedTempoWave.start(seed, 'Tempo')).toBe('changed')
})

it('stays silent for a run replaced by a newer start()', async () => {
  let release!: () => void
  const gate = new Promise<void>((resolve) => { release = resolve })
  deps.candidates.mockImplementationOnce(async () => { await gate; return [{ ref: 'a' }] })
  const first = fixedTempoWave.start(seed, 'Tempo')
  const second = fixedTempoWave.start(seed, 'Tempo')
  release()
  expect(await second).toBe('active')
  expect(await first).toBe('idle')
  expect(fixedTempoWave.status).toBe('active')
})

it.each([true, false])('пауза при подготовке запрещает только запуск другой записи, текущая %s', async current => {
  deps.candidates.mockImplementationOnce(async () => {
    deps.player.pauseGeneration++
    return [{ ref: 'a' }]
  })
  const result = await fixedTempoWave.start(current ? seed : { ref: 'other' } as never, 'Tempo')
  expect(result).toBe(current ? 'active' : 'unsafe')
  expect(deps.player.launchFixedTempo).toHaveBeenCalledTimes(current ? 1 : 0)
})

it('checks B and uses its analysis while A is playing', async () => {
  const other = { ref: 'other' } as never
  expect(await fixedTempoWave.start(other, 'Tempo')).toBe('active')
  expect(deps.api.streamUrl).toHaveBeenCalledWith('other', other)
  expect(deps.candidates).toHaveBeenCalledWith(other, ['other'], expect.any(String))
  expect(deps.player.launchFixedTempo).toHaveBeenCalledWith(other, expect.any(Array), expect.any(String), 'Tempo',
    expect.objectContaining({ seedRef: 'other' }), expect.objectContaining({ stream: { kind: 'file' } }))
})

it('keeps A and its tail on unavailable B or stream failure', async () => {
  expect(await fixedTempoWave.start({ ref: 'other', available: false } as never, 'Tempo')).toBe('unavailable')
  expect(deps.api.streamUrl).not.toHaveBeenCalled()
  deps.api.streamUrl.mockRejectedValueOnce(new Error('network'))
  expect(await fixedTempoWave.start({ ref: 'other' } as never, 'Tempo')).toBe('failed')
  expect(deps.candidates).not.toHaveBeenCalled()
  expect(deps.player.launchFixedTempo).not.toHaveBeenCalled()
  expect(deps.player.upNext).toEqual([{ ref: 'old' }])
})

it.each(['duplicate', 'relogin'])('discards pending start on %s even with the same ref and user', async change => {
  deps.candidates.mockImplementationOnce(async () => {
    if (change === 'duplicate') deps.player.entryIds[0]++
    else deps.account.sessionGeneration++
    return [{ ref: 'a' }]
  })
  expect(await fixedTempoWave.start(seed, 'Tempo')).toBe('changed')
  expect(deps.player.launchFixedTempo).not.toHaveBeenCalled()
})

it.each(['edit', 'duplicate', 'relogin'])('discards pending refill on %s without losing candidates', async change => {
  await fixedTempoWave.start(seed, 'Tempo')
  const session = fixedTempoWave['session']!
  deps.analysis.mockImplementationOnce(async ref => {
    if (change === 'edit') deps.player.recommendationIntentGeneration++
    if (change === 'duplicate') deps.player.entryIds[0]++
    if (change === 'relogin') deps.account.sessionGeneration++
    return deps.analysis(ref)
  })
  deps.candidates.mockResolvedValueOnce([{ ref: 'c' }])
  await fixedTempoWave['refill'](session)
  expect(deps.player.addToQueue).not.toHaveBeenCalled()
  expect(session.seen.has('c')).toBe(false)
})

it('a pending refill cannot stall the replacement session or append its old result', async () => {
  await fixedTempoWave.start(seed, 'Tempo')
  let release!: () => void
  const gate = new Promise<void>(resolve => { release = resolve })
  deps.candidates.mockImplementationOnce(async () => { await gate; return [{ ref: 'stale' }] })
  const pending = fixedTempoWave['refill'](fixedTempoWave['session']!)
  fixedTempoWave.stop()
  await fixedTempoWave.start(seed, 'Tempo')
  deps.candidates.mockResolvedValueOnce([{ ref: 'fresh' }])
  await fixedTempoWave['refill'](fixedTempoWave['session']!)
  release()
  await pending
  expect(deps.player.addToQueue).toHaveBeenCalledExactlyOnceWith([{ ref: 'fresh' }], false, false, true)
})

it('uses sound alone for a seed with bars but no stable grid', async () => {
  deps.analysis.mockImplementationOnce(async ref => ({ ...await deps.analysis(ref), gridStable: false }))
  expect(await fixedTempoWave.start(seed, 'Tempo')).toBe('active')
  expect(deps.player.launchFixedTempo.mock.calls[0][4]).toBeUndefined()
})

it('bounds the seed wait and preserves the previous queue', async () => {
  vi.useFakeTimers()
  try {
    deps.analysis.mockImplementationOnce(() => new Promise(() => {}))
    const pending = fixedTempoWave.start(seed, 'Tempo')
    await vi.advanceTimersByTimeAsync(12_001)
    expect(await pending).toBe('failed')
    expect(deps.player.launchFixedTempo).not.toHaveBeenCalled()
    expect(deps.player.upNext).toEqual([{ ref: 'old' }])
  } finally { vi.useRealTimers() }
})

it('при играющей A отличает потерю сети, недоступное превью и пустую карту B', async () => {
  const b = { ref: 'ym:B' } as never
  deps.api.streamUrl.mockRejectedValueOnce(new TypeError('Failed to fetch'))
  expect(await fixedTempoWave.start(b, 'Tempo')).toBe('network')
  deps.api.streamUrl.mockResolvedValueOnce({ kind: 'file', preview: true } as { kind: string })
  expect(await fixedTempoWave.start(b, 'Tempo')).toBe('unavailable')
  deps.analysis.mockImplementationOnce(async ref => ({
    ...await deps.analysis(ref), bars: { energy: [], low: [], onsets: [], mid: [] },
  }))
  expect(await fixedTempoWave.start(b, 'Tempo')).toBe('no-grid')
  deps.candidates.mockImplementationOnce(async () => {
    deps.offline.on = true
    return [{ ref: 'late' }]
  })
  expect(await fixedTempoWave.start(b, 'Tempo')).toBe('offline')
  expect(deps.player.launchFixedTempo).not.toHaveBeenCalled()
  expect(deps.player.current.ref).toBe('seed')
  expect(deps.player.upNext).toEqual([{ ref: 'old' }])
})

it('читает карты из базы, не тратит анализ на дубли и не ждёт холодный запрос при готовом совпадении', async () => {
  const hit = await deps.analysis('hit')
  const other = await deps.analysis('ym:B')
  deps.cache.set('ym:B', other)
  deps.analysis.mockClear()
  deps.candidates.mockResolvedValueOnce(['cold', 'hit', 'hit', 'ym:B'].map(ref => ({ ref })))
  deps.warm.mockImplementationOnce(async (refs, active) => {
    expect(refs).toEqual(['cold', 'hit'])
    expect(active()).toBe(false)
    deps.cache.set('hit', hit)
  })
  expect(await fixedTempoWave.start({ ref: 'ym:B' } as never, 'Tempo')).toBe('active')
  expect(deps.warm).toHaveBeenCalledTimes(1)
  expect(deps.analysis).not.toHaveBeenCalled()
  expect(deps.player.launchFixedTempo.mock.calls[0][1]).toEqual([{ ref: 'hit' }])
})

it.each([1, 2])('отдаёт %i готовых за 350 мс при зависшем анализе соседней песни', async count => {
  vi.useFakeTimers()
  const base = deps.analysis.getMockImplementation()!
  try {
    deps.candidates.mockResolvedValueOnce(['a', 'b', 'slow'].slice(2 - count).map(ref => ({ ref })))
    type Probe = Awaited<ReturnType<typeof base>>
    let resolve!: (value: Probe) => void
    const answer = new Promise<Probe>(done => { resolve = done })
    deps.analysis.mockImplementation(ref => ref === 'slow' ? answer : base(ref))
    const pending = fixedTempoWave.start(seed, 'Tempo')
    await vi.advanceTimersByTimeAsync(349)
    expect(deps.player.launchFixedTempo).not.toHaveBeenCalled()
    await vi.advanceTimersByTimeAsync(1)
    expect(await pending).toBe('active')
    expect(deps.player.launchFixedTempo.mock.calls[0][1]).toHaveLength(count)
    expect(fixedTempoWave['session']?.seen.has('slow')).toBe(false)
    resolve(await base('slow'))
    await vi.advanceTimersByTimeAsync(1)
    expect(deps.player.launchFixedTempo).toHaveBeenCalledTimes(1)
    expect(deps.player.addToQueue).not.toHaveBeenCalled()
  } finally {
    deps.analysis.mockImplementation(base)
    vi.useRealTimers()
  }
})

it('ограничивает общее ожидание 25 секундами и не запускает четвёртую группу по истечении времени', async () => {
  vi.useFakeTimers()
  const base = deps.analysis.getMockImplementation()!
  try {
    deps.candidates.mockResolvedValueOnce(Array.from({ length: 12 }, (_, i) => ({ ref: 'sc:' + i })))
    deps.analysis.mockImplementation(ref => ref === 'seed' ? base(ref) : new Promise(() => {}))
    const pending = fixedTempoWave.start(seed, 'Tempo')
    await vi.advanceTimersByTimeAsync(24_999)
    expect(fixedTempoWave.status).toBe('loading')
    await vi.advanceTimersByTimeAsync(1)
    expect(await pending).toBe('failed')
    expect(deps.analysis).toHaveBeenCalledTimes(10)
    expect(deps.player.launchFixedTempo).not.toHaveBeenCalled()
  } finally {
    deps.analysis.mockImplementation(base)
    vi.useRealTimers()
  }
})

it('отмена не ждёт провайдера и снимает таймеры запроса', async () => {
  vi.useFakeTimers()
  try {
    deps.candidates.mockImplementationOnce(() => new Promise(() => {}))
    const pending = fixedTempoWave.start(seed, 'Tempo')
    await vi.advanceTimersByTimeAsync(1)
    expect(deps.candidates).toHaveBeenCalledTimes(1)
    fixedTempoWave.stop()
    expect(await pending).toBe('idle')
    await vi.advanceTimersByTimeAsync(1)
    expect(vi.getTimerCount()).toBe(0)
    expect(deps.player.launchFixedTempo).not.toHaveBeenCalled()
  } finally { vi.useRealTimers() }
})
