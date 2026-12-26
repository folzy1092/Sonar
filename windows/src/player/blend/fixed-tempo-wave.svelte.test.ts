import { beforeEach, expect, it, vi } from 'vitest'

const deps = vi.hoisted(() => ({
  account: { user: { id: 'owner' }, signedIn: true, sessionGeneration: 0 },
  player: {
    entryIds: [10, 11], pos: 0,
    context: 'favorites',
    recommendationIntentGeneration: 0,
    current: { ref: 'seed' },
    order: [0, 1],
    upNext: [{ ref: 'old' }],
    fixedTempoPlaying: 150,
    fixedTempoSeedRate: vi.fn(async (_ref: string) => 1),
    launchFixedTempo: vi.fn(async (_seed: unknown, _next: unknown[], _sc: string, _title: string, _rate: number) => true),
    endFixedTempo: vi.fn(),
    addToQueue: vi.fn(),
  },
  analysis: vi.fn(async (ref: string, _priority?: string) => ({ ref, bpm: 150, bpmConf: 0.9, gridStable: true,
    bars: { energy: [0.7], low: [0.6], onsets: [0.5], mid: [0.5] } })),
  api: { cacheTracks: vi.fn(async (_item: unknown) => {}) },
  candidates: vi.fn(async (_seed: unknown, _exclude: string[], _sid: string) => [{ ref: 'a' }, { ref: 'b' }]),
  offline: { on: false, allows: (_t: unknown) => true },
}))
vi.mock('../player.svelte', () => ({ player: deps.player }))
vi.mock('../my-wave.svelte', () => ({ wave: { seedCandidates: deps.candidates } }))
vi.mock('./analyze.svelte', () => ({ blendAnalysis: { request: deps.analysis, peek: () => undefined } }))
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
  vi.clearAllMocks()
  deps.player.launchFixedTempo.mockImplementation(async (_seed, items, scope) => {
    deps.player.context = scope
    deps.player.upNext = items as { ref: string }[]
    return true
  })
})

it('launches with only verified candidates; leaving releases the speed override', async () => {
  expect(await fixedTempoWave.start(seed, 'Tempo')).toBe('active')
  expect(deps.player.launchFixedTempo).toHaveBeenCalledWith(
    seed, [{ ref: 'a' }, { ref: 'b' }], expect.stringMatching(/^tempo:/), 'Tempo', 1)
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

it('rejects a different seed without probes, recommended candidates or queue mutation', async () => {
  expect(await fixedTempoWave.start({ ref: 'other' } as never, 'Tempo')).toBe('start-seed')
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
