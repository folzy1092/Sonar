import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { Track } from '../lib/api'
import type { ServerSubscription } from '../lib/subscription'

vi.mock('../lib/subscription-signature', () => ({
  verifiedSubscription: (_id: string, sub: ServerSubscription | null | undefined) =>
    sub && sub.sig === 'ok' ? sub : { deep: false, plan: null, until: null, via: null, limits: true },
}))

const { account } = await import('../lib/account.svelte')
const { freeTest } = await import('../lib/free-test.svelte')
const { settings } = await import('../lib/settings.svelte')
const { player } = await import('./player.svelte')
const { makeFixedTempoTarget } = await import('./blend/fixed-tempo')
type Analysis = import('./blend/analysis').BlendAnalysis

const DEV: ServerSubscription = { deep: true, plan: 'echo', until: 4_000_000_000_000, via: 'own', limits: true, dev: true, iat: 1, sig: 'ok' }
const track = (ref: string): Track => ({ ref, title: ref, artist: 'A', artists: [], album: null, duration_ms: 240_000,
  cover_url: null, url: null, explicit: false, available: true })
const analysis = (ref: string, bpm = 120) => ({ ref, bpm, bpmConf: 0.9, gridStable: true }) as Analysis

type Internals = { fixedTempo: unknown }
const p = player as unknown as Internals

beforeEach(() => {
  account.user = { id: 'dev-1', subscription: DEV } as never
  freeTest.sync(account.user)
  vi.spyOn(settings, 'get').mockImplementation((key) => (key === 'audio.blend' ? true : (false as never)))
  player.tracks = [track('sc:a')]
  player.order = [0]
  player.pos = 0
  player.context = 'tempo:t'
  player.blendAnalysisOf = (ref) => analysis(ref, 120)
  p.fixedTempo = null
})

afterEach(() => {
  freeTest.disable()
  p.fixedTempo = null
  account.user = null
  player.blendAnalysisOf = () => null
  vi.restoreAllMocks()
})

describe('player.blendOn и режим тестирования Free', () => {
  it('Dev с Deep и включённым тумблером — сведение включено', () => {
    expect(player.blendOn).toBe(true)
  })

  it('тест Free — тумблер не сводит, выход из теста возвращает сведение', () => {
    expect(freeTest.enable(account.user)).toBe(true)
    expect(player.blendOn).toBe(false)
    freeTest.disable()
    expect(player.blendOn).toBe(true)
  })

  it('«В темпе трека» сохраняет выбранное состояние сведения', () => {
    freeTest.enable(account.user)
    p.fixedTempo = { scope: 'tempo:t', target: makeFixedTempoTarget(analysis('sc:a', 120), 1)! }
    expect(player.fixedTempoPlaying).toBe(120)
    expect(player.blendOn).toBe(false)
    p.fixedTempo = null
    expect(player.blendOn).toBe(false)
    freeTest.disable()
    expect(player.blendOn).toBe(true)
  })
})

it('подбор по темпу при выключенном сведении не включает DJ', () => {
  vi.mocked(settings.get).mockReturnValue(false as never)
  p.fixedTempo = { scope: player.context, target: makeFixedTempoTarget(analysis('sc:a'), 1) }
  expect(player.fixedTempoActive).toBe(true)
  expect(player.blendOn).toBe(false)
})
