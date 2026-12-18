import { describe, expect, it } from 'vitest'
import type { ArtistRef, Track } from './api'
import { canStartArtists, enqueueServiceEvent, pendingEvents, searchArtistOptions, serviceRevision, starterFromLikes, toggleStarter, type ArtistDecision } from './first-artists'

const artist = (n: number, name = 'Artist', prefix = 'sca'): ArtistRef => ({ ref: `${prefix}:${n}`, name, avatar_url: null })
const track = (n: number, ...artists: ArtistRef[]): Track =>
  ({ ref: `sc:${n}`, title: 'Track ' + n, artists, available: true } as Track)

describe('first artists', () => {
  it('counts track credits once per actual track, keeps first tie, caps to eight', () => {
    const source = [track(1, artist(1), artist(2), artist(2)), track(1, artist(1)), track(2, artist(2)),
      track(3, artist(3), artist(0), artist(6, 'Other provider', 'yma')), ...Array.from({ length: 10 }, (_, n) => track(10 + n, artist(10 + n)))]
    const result = starterFromLikes(source, 'sc')
    expect(result.map(a => a.ref)).toEqual(['sca:2', 'sca:1', 'sca:3', 'sca:10', 'sca:11', 'sca:12', 'sca:13', 'sca:14'])
    expect(result[0].example).toBe('Track 1')
  })
  it('does not merge the same name or make refs from text', () => {
    const rows = searchArtistOptions([artist(1, 'Same'), artist(2, 'Same')], [track(7, artist(2, 'Same'), { ...artist(3), ref: '' })], 'sc')
    expect(rows.map(a => [a.ref, a.example])).toEqual([['sca:1', ''], ['sca:2', 'Track 7']])
    expect(searchArtistOptions([], [track(7, artist(2))], 'sc')[0].ref).toBe('sca:2')
  })
  it('does not evict the earlier choice at the max', () => {
    const [a, b, c] = searchArtistOptions([artist(1), artist(2), artist(3)], [], 'sc')
    expect(toggleStarter([a, b], c)).toEqual([a, b])
    expect(toggleStarter([a, b], a)).toEqual([b])
  })
  it('replays confirmed events in order and guards stale/missing service decisions', () => {
    const pending: ArtistDecision = { status: 'pending', pendingService: 'sc', connectionGeneration: 3, serviceGenerations: { sc: 3 }, artists: [] }
    expect(canStartArtists(pending, ['ym'])).toBe(false)
    expect(canStartArtists({ ...pending, connectionGeneration: null }, ['sc'])).toBe(false)
    expect(canStartArtists(pending, ['ym', 'sc'])).toBe(true)
    expect(canStartArtists({ ...pending, status: 'skipped' }, ['sc'])).toBe(false)
    let events = enqueueServiceEvent([], { source: 'sc', connected: true, expectedGeneration: 3 })
    events = enqueueServiceEvent(events, { source: 'sc', connected: true, expectedGeneration: 3 })
    events = enqueueServiceEvent(events, { source: 'sp', connected: true, expectedGeneration: 0 })
    events = enqueueServiceEvent(events, { source: 'sc', connected: false, expectedGeneration: 4 })
    expect(pendingEvents(JSON.stringify(events))).toEqual([
      { source: 'sc', connected: true, expectedGeneration: 3 }, { source: 'sp', connected: true, expectedGeneration: 0 }, { source: 'sc', connected: false, expectedGeneration: 4 },
    ])
    expect(serviceRevision(pending, events, 'sc')).toBe(5)
    expect(serviceRevision(pending, events, 'sp')).toBe(1)
    expect(pendingEvents('[{"source":"sc","connected":true}]')).toEqual([])
    expect(pendingEvents('corrupt')).toEqual([])
  })
})
