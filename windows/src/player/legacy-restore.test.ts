import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { api, type Track } from '../lib/api'
import { player } from './player.svelte'

function deferred<T>() {
  let resolve!: (value: T) => void
  const promise = new Promise<T>(done => { resolve = done })
  return { promise, resolve }
}

const track = (ref: string): Track => ({
  ref, title: ref, artist: 'A', artists: [], album: null, duration_ms: 60_000,
  cover_url: null, url: null, explicit: false, available: true,
})

describe.each(['player_state', 'snapshot v2'])('восстановление %s', (format) => {
  const restore = () => format === 'player_state' ? player['applyLegacy']('queue', 'u1') : player['applySnapshot']({
    v: 2, account: 'u1', seq: 7, saved_at: 1000, tracks: [track('sc:old')], index: 0, position_ms: 10_000,
    shuffle: false, repeat: 'off', context: 'old-list', context_title: null,
  }, 'queue')

  beforeEach(() => {
    player.tracks = []
    player.order = []
    player.pos = 0
    player['snapAccount'] = 'u1'
    vi.spyOn(api, 'loadPlayerState').mockResolvedValue({
      tracks: [track('sc:old')],
      state: { device_id: null, ref: 'sc:old', context: 'old-list', is_playing: false, position_ms: 10_000,
        queue: ['sc:old'], queue_index: 0, shuffle: false, repeat: 'off', client_ts: 1 },
    })
    vi.spyOn(api, 'getSetting').mockResolvedValue(null)
    vi.spyOn(api, 'cacheTracks').mockResolvedValue(undefined)
    vi.spyOn(api, 'mediaUpdate').mockResolvedValue(undefined)
  })
  afterEach(() => vi.restoreAllMocks())

  it('сохраняет новый выбор, сделанный во время чтения офлайн-состояния', async () => {
    const gate = deferred<boolean>()
    const started = deferred<void>()
    vi.spyOn(api, 'offlineState').mockImplementation(() => { started.resolve(); return gate.promise })
    const pending = restore()
    await started.promise
    await player.playList([track('sc:new')], 0, 'new-list')
    gate.resolve(false)
    await pending
    expect(player.current?.ref).toBe('sc:new')
    expect(player.context).toBe('new-list')
  })

  it('не применяет старую очередь к сменившемуся аккаунту после чтения офлайн-файлов', async () => {
    vi.spyOn(api, 'offlineState').mockResolvedValue(true)
    const gate = deferred<string[]>()
    const started = deferred<void>()
    vi.spyOn(api, 'offlineRefs').mockImplementation(() => { started.resolve(); return gate.promise })
    const pending = restore()
    await started.promise
    player['snapAccount'] = 'u2'
    gate.resolve(['sc:old'])
    await pending
    expect(player.tracks).toEqual([])
    expect(player.current).toBeNull()
  })

  it('без вмешательства восстанавливает прежний трек на паузе с прежней позиции', async () => {
    vi.spyOn(api, 'offlineState').mockResolvedValue(false)
    await restore()
    expect(player.current?.ref).toBe('sc:old')
    expect(player.playing).toBe(false)
    expect(player.positionMs).toBe(10_000)
  })
})
