import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { api, type StreamUrl, type Track } from '../lib/api'
import { privateSession } from '../lib/private-session.svelte'
import { player } from './player.svelte'
import { partyContext } from './blend/party-core'

const tr = (ref: string): Track => ({ ref, title: ref, artist: 'A', artists: [], album: null, duration_ms: 60_000,
  cover_url: null, url: null, explicit: false, available: true })
const stream: StreamUrl = { kind: 'file', url: 'http://127.0.0.1/test', quality: 'test', via: null, source: null }
const seed = [tr('sc:2'), tr('sc:1')]
beforeEach(() => {
  player['audio'] = {} as HTMLAudioElement
  player.tracks = seed.slice(); player.order = [1, 0]; player.pos = 0
  player.context = 'library'; player.contextTitle = 'My list'; player.playing = false
  player.error = null; player.fallbackNeeded = false
  vi.spyOn(api, 'cacheTracks').mockResolvedValue(undefined)
  vi.spyOn(player, 'setRecapFade').mockImplementation(() => {})
})
afterEach(() => { player['audio'] = null; vi.restoreAllMocks() })

it('decoder refusal restores ordered tracks and context without consuming the next URL intent', async () => {
  const gen = player.intentGeneration
  let whileLoading: string | null | undefined
  // Only the media backend is substituted. playList, snapshotQueue, restoreQueue and intent are real.
  vi.spyOn(player as unknown as { load: (play: boolean) => Promise<void> }, 'load').mockImplementation(async play => {
    if (play) {
      expect(player.settledRef('sc:99')).toBe(false)
      whileLoading = player['snapshotBody']('u', 42) ? 'written' : null
      player.error = 'decoder refused stream'
    }
  })
  expect(await player.playShared(tr('sc:99'), stream, () => 'u', () => true)).toBe(false)
  expect(whileLoading).toBeNull()
  expect(player.current?.ref).toBe('sc:1')
  expect(player.order).toEqual([1, 0])
  expect(player.tracks.map(t => t.ref)).toEqual(['sc:2', 'sc:1'])
  expect([player.context, player.contextTitle]).toEqual(['library', 'My list'])
  expect(player.intentGeneration).toBe(gen)
})

it.each(['room:42', 'wave', 'artist-walk', 'recap', partyContext('party')])(
  'does not mutate or start a decoder over protected session %s', async context => {
    player.context = context
    const load = vi.spyOn(player as unknown as { load: () => Promise<void> }, 'load')
    expect(await player.playShared(tr('sc:99'), stream, () => 'u', () => true)).toBe(false)
    expect(player.current?.ref).toBe('sc:1')
    expect(player.context).toBe(context)
    expect(load).not.toHaveBeenCalled()
  },
)

it('protects the active tempo session but an explicit exit frees links without replacing the queue', () => {
  player.context = 'tempo:session-id'
  player['fixedTempo'] = { scope: player.context, target: { bpm: 120 } as never }
  expect(player.sharedSessionProtected).toBe(true)
  player.endFixedTempo()
  expect(player.sharedSessionProtected).toBe(false)
  expect(player.order).toEqual([1, 0])
})

it('rejects a different seed or an unready decoder before mutating shuffle, session or queue', async () => {
  player.shuffle = true
  const queue = player.order
  for (const [ref, readyState] of [['sc:99', 4], ['sc:1', 1]] as const) {
    player['audio'] = { readyState } as HTMLAudioElement
    expect(await player.launchFixedTempo(tr(ref), [tr('sc:3')], 'tempo:test', 'Tempo')).toBe(false)
    expect(player.order).toBe(queue)
    expect(player.context).toBe('library')
    expect(player.shuffle).toBe(true)
  }
  player.shuffle = false
})

it.each(['accepted', 'refused', 'cancelled'])('tempo from B during A with prepared stream %s', async state => {
  player['audio'] = { readyState: 4 } as HTMLAudioElement
  player.entryIds = [21, 22]
  const before = player.entryIds.slice()
  let latest = true
  const load = vi.spyOn(player as unknown as { load: (play: boolean) => Promise<void> }, 'load')
    .mockImplementation(async play => {
      if (!play) return
      if (state === 'refused') player.error = 'decoder error'
      if (state === 'cancelled') latest = false
    })
  try {
    const ok = await player.launchFixedTempo(tr('sc:99'), [tr('sc:3')], 'tempo:new', 'Tempo', undefined,
      { stream, latest: () => latest })
    expect(ok).toBe(state === 'accepted')
    expect(load.mock.calls[0]).toEqual([true, 0, false, 0, { ref: 'sc:99', stream }, privateSession.mark()])
    if (ok) {
      expect(player.current?.ref).toBe('sc:99')
      expect(player.upNext.map(track => track.ref)).toEqual(['sc:3'])
      expect(player.fixedTempoActive).toBe(true)
      expect(player.fixedTempoPlaying).toBeNull()
    } else {
      expect(player.current?.ref).toBe('sc:1')
      expect(player.entryIds).toEqual(before)
      expect(player.context).toBe('library')
    }
  } finally {
    player.endFixedTempo()
  }
})

it.each([false, true])('возвращает прежний подбор после отказа нового источника с учётом ручного выхода %s', async exit => {
  player.context = 'tempo:original'
  player['fixedTempo'] = { scope: player.context, target: { bpm: 145 } as never }
  player['audio'] = { readyState: 4 } as HTMLAudioElement
  vi.spyOn(player as unknown as { load: (play: boolean) => Promise<void> }, 'load').mockImplementation(async play => {
    if (!play) return
    if (exit) player.endFixedTempo()
    player.error = 'decoder error'
  })
  try {
    const result = await player.launchFixedTempo(tr('sc:99'), [tr('sc:3')], 'tempo:next', 'Tempo', undefined,
      { stream, latest: () => true })
    expect(result).toBe(false)
    expect(player.context).toBe('tempo:original')
    expect(player.fixedTempoActive).toBe(!exit)
    expect(player.fixedTempoPlaying).toBe(exit ? null : 145)
  } finally {
    player.endFixedTempo()
  }
})
