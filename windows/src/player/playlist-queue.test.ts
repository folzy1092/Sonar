import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { api, type ListTrack, type Playlist, type StreamUrl, type Track } from '../lib/api'
import * as subscription from '../lib/my-subscription.svelte'
import { player } from './player.svelte'
import { playlistRow, saveOrigins, sourceOf } from './playlist-queue'
import { queueExtra } from './queue'
import { buildSnapshot, parseSnapshot } from './snapshot'

const list = 'pl_test'
const context = 'playlist:' + list
const entry = (n: number): ListTrack => ({
  item_id: 'k' + n, ref: 'sc:' + (n === 501 ? 50 : n), title: 'Трек ' + n, artist: 'Исполнитель', artists: [],
  available: true, added_at: n, duration_ms: 60000, album: null, cover_url: null, url: null, explicit: false,
})
const rows = Array.from({ length: 503 }, (_, i) => entry(i + 1))
const full = (tracks = rows) => ({ id: list, tracks, collaborators: [], owner: null } as unknown as Playlist)
const ids = () => player.order.map(i => sourceOf(player.tracks[i])?.item ?? '-')
const stream = (ref: string): StreamUrl => ({ kind: 'file', url: 'http://localhost/' + ref, via: null, source: null, quality: 'test' })

function deck(src = '') {
  const d = { src, paused: !src, currentTime: 0, playbackRate: 1, defaultPlaybackRate: 1, preservesPitch: true,
    play: vi.fn(async () => { d.paused = false }), pause: vi.fn(() => { d.paused = true }),
    removeAttribute: vi.fn(() => { d.src = '' }), load: vi.fn() }
  return d as unknown as HTMLAudioElement
}
let limited = false
async function change(value = true) {
  limited = value
  await player['refreshPlaylistAccess']()
}
beforeEach(() => {
  limited = false
  vi.useFakeTimers()
  vi.spyOn(subscription, 'myQuotasOn').mockImplementation(() => limited)
  vi.spyOn(api, 'playlist').mockResolvedValue(full())
  vi.spyOn(api, 'streamUrl').mockImplementation(async ref => stream(ref))
  vi.spyOn(api, 'cacheTracks').mockResolvedValue(undefined)
  vi.spyOn(api, 'mediaUpdate').mockResolvedValue(undefined)
  vi.spyOn(api, 'trackSound').mockResolvedValue(null)
  vi.spyOn(api, 'recentKeep').mockResolvedValue(undefined)
  vi.spyOn(api, 'offlineState').mockResolvedValue(false)
  vi.spyOn(api, 'fillTracks').mockResolvedValue({ tracks: [], failed: [] })
  vi.spyOn(player as unknown as { saveState(): void }, 'saveState').mockImplementation(() => {})
  player['snapAccount'] = 'u1'
  player.shuffle = false
  player.repeat = 'off'
})
afterEach(() => {
  player.onQueueEnd = null
  player['resetQueueAudio']()
  player['decks'] = []
  player['audio'] = null
  vi.useRealTimers()
  vi.restoreAllMocks()
})

it('T04. 499 → 500 → конец, предыдущий, повтор списка и отдельный автоплей', async () => {
  limited = true
  await player.playList(rows, 498, context)
  expect(player.tracks).toHaveLength(500)
  expect(sourceOf(player.current)?.item).toBe('k499')
  await player.next()
  expect(sourceOf(player.current)?.item).toBe('k500')
  await player.next()
  expect(player.ended).toBe(true)
  await player.prev()
  expect(sourceOf(player.current)?.item).toBe('k499')
  player.repeat = 'all'
  await player.next(false)
  await player.next(false)
  expect(sourceOf(player.current)?.item).toBe('k1')
  player.repeat = 'off'
  const end = player.onQueueEnd = vi.fn(() => true)
  await player.playPos(499)
  await player.next(false)
  expect(end).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({ item_id: 'k500' }))
})

it('T10. Вставка поверх Любимых, тот же ref и разные источники. Повторная проверка при правке', async () => {
  const liked = { ...entry(501), item_id: 'liked' }
  await player.playList([liked], 0, 'favorites')
  await player.addToQueue([playlistRow(entry(501), list)], false)
  await player.playNextFromMenu(playlistRow(entry(50), list))
  expect(api.playlist).not.toHaveBeenCalled()
  const idsBefore = player.entryIds.slice()
  expect(ids()).toEqual(['-', 'k50', 'k501'])
  await change()
  expect(ids()).toEqual(['-', 'k50'])
  expect(player.manualIndices.size).toBe(1)
  expect(player.current?.ref).toBe('sc:50')
  vi.mocked(api.playlist).mockResolvedValueOnce(full(rows.slice(1)))
  await player['refreshPlaylistAccess'](list)
  expect(ids()).toEqual(['-', 'k50', 'k501'])
  expect(player.entryIds).toEqual(idsBefore)
  await player['refreshPlaylistAccess'](list)
  await player.addToQueue([playlistRow(entry(501), list)], false)
  expect(ids()).toEqual(['-', 'k50'])
  await change(false)
  expect(ids()).toEqual(['-', 'k50', 'k501'])
  expect(player.playing).toBe(false)
})

it('T10. Снимок сохраняет происхождение вхождений и индексы после окна. Закрытое не возобновляется', async () => {
  const tracks: Track[] = [playlistRow(entry(501), list), entry(50), playlistRow(entry(500), list)]
  const saved = buildSnapshot({ tracks, context: 'favorites', contextTitle: 'Личное', account: 'u1', seq: 1, savedAt: 0,
    pos: 0, order: [0, 2, 1], positionMs: 22000, repeat: 'one', shuffle: true, autoRefs: [], manualIndices: new Set([0, 2]) })!
  expect(saved.playlist_entries).toEqual([[0, 'sc:50', list, 'k501'], [2, 'sc:500', list, 'k500']])
  expect(queueExtra([0, 2, 1], [], tracks).playlist_entries).toEqual(saved.playlist_entries)
  const parsed = parseSnapshot(JSON.stringify(saved), 'u1')!
  limited = true
  await player['applySnapshot'](parsed, 'queue')
  expect(ids()).toEqual(['k500', '-'])
  expect(player.positionMs).toBe(0)
  expect(player.playing).toBe(false)
  expect(api.streamUrl).not.toHaveBeenCalled()
  expect(player.manualIndices.size).toBe(1)
  await change(false)
  expect(ids()).toEqual(['k501', 'k500', '-'])
  expect(sourceOf(player.current)?.item).toBe('k500')
  expect(saveOrigins(player.tracks)).toEqual(saved.playlist_entries)
})

it('T10. Поздний ответ для подготовленной деки B не запускает 501 после смены доступа', async () => {
  await player.playList([entry(500), entry(501)], 0, context)
  const a = deck('a'), b = deck()
  a.currentTime = 54
  player['audio'] = a
  player['decks'] = [a, b]
  player.playing = true
  let ready!: (s: StreamUrl) => void
  vi.mocked(api.streamUrl).mockImplementationOnce(() => new Promise(resolve => { ready = resolve }))
  const pending = player['crossfade'](1, 5000)
  const abort = vi.spyOn(player.blend, 'abort')
  await change()
  ready(stream('sc:50'))
  await pending
  expect(b.play).not.toHaveBeenCalled()
  expect(abort).toHaveBeenCalled()
  expect(ids()).toEqual(['k500'])
  expect(player['fading']).toBeNull()
  expect(player.playing).toBe(true)
  expect(player.positionMs).toBe(54000)
  expect(a.pause).not.toHaveBeenCalled()
  expect(a.play).not.toHaveBeenCalled()
})

it.each(['pause', 'end'])('T12. Только уже слышимое вхождение до первой остановки (%s)', async action => {
  await player.playList([entry(500), entry(501), entry(502)], 1, context)
  const a = deck('a')
  player['audio'] = a
  player['decks'] = [a]
  player.playing = true
  player['heardEntry'] = player.entryIds[player.order[player.pos]]
  player.repeat = 'one'
  await change()
  expect(ids()).toEqual(['k500', 'k501'])
  expect(a.pause).not.toHaveBeenCalled()
  player.seek(12000)
  expect(a.currentTime).toBe(0)
  if (action === 'pause') player.pause()
  else await player.next(false)
  expect(ids()).toEqual(['k500'])
  expect(a.paused).toBe(true)
  expect(a.play).not.toHaveBeenCalled()
  expect(api.streamUrl).not.toHaveBeenCalled()
  await change(false)
  expect(ids()).toEqual(['k500', 'k501', 'k502'])
  expect(a.play).not.toHaveBeenCalled()
})

it('T10. Старый снимок без ID не привязывает неоднозначную копию к первой строке, ручная остаётся', async () => {
  limited = true
  await player['applySnapshot']({
    v: 2, account: 'u1', seq: 2, saved_at: 1, tracks: [entry(50), entry(500), entry(501)].map(t => ({ ...t, item_id: undefined })),
    index: 0, position_ms: 33000, context, context_title: null, repeat: 'off', shuffle: false, manual_indices: [2],
  }, 'queue')
  expect(player.tracks.map(row => row.ref)).toEqual(['sc:50'])
  expect(player.manualIndices).toEqual(new Set([0]))
  expect(player.positionMs).toBe(0)
})

it('T10. Повреждённые позиции источника не переносятся на другую песню', () => {
  const body = buildSnapshot({ tracks: [playlistRow(entry(500), list), entry(501)], context: null, contextTitle: null,
    account: 'u1', seq: 1, savedAt: 1, pos: 0, order: [0, 1], positionMs: 0, repeat: 'off', shuffle: false, autoRefs: [] })!
  body.playlist_entries![0][0] = 1
  expect(parseSnapshot(JSON.stringify(body), 'u1')).toBeNull()
})

it('T12. Поздний ответ для прежнего профиля не изменяет новую очередь', async () => {
  limited = true
  let ready!: (p: Playlist) => void
  vi.mocked(api.playlist).mockImplementationOnce(() => new Promise(resolve => { ready = resolve }))
  const pending = player.playList([entry(500)], 0, context)
  player['resetQueueAudio']()
  await player.playList([entry(501)], 0, 'favorites')
  ready(full())
  await pending
  expect(player.context).toBe('favorites')
  expect(player.current?.ref).toBe('sc:50')
  expect(ids()).toEqual(['-'])
})

it('T12. Пауза на закрытой записи и смена режима без самозапуска', async () => {
  await player.playList([entry(500), entry(501)], 1, context)
  const a = deck('a')
  a.pause()
  player['audio'] = a
  player['decks'] = [a]
  player.positionMs = 7000
  await change()
  expect(ids()).toEqual(['k500'])
  expect(a.src).toBe('')
  expect(player.positionMs).toBe(0)
  await change(false)
  expect(ids()).toEqual(['k500', 'k501'])
  expect(a.play).not.toHaveBeenCalled()
  expect(api.streamUrl).not.toHaveBeenCalled()
})

it('T10. Полный прежний сегмент получает актуальные ID, а независимое вхождение внутри остаётся своим', async () => {
  limited = true
  const old = rows.map(({ item_id: _, added_at: __, ...track }) => track)
  old.splice(10, 0, entry(50))
  await player['applySnapshot']({
    v: 2, account: 'u1', seq: 1, saved_at: 1, tracks: old, index: 50, position_ms: 1234,
    context, context_title: null, repeat: 'off', shuffle: false, manual_indices: [10],
  }, 'queue')
  expect(ids()).toHaveLength(501)
  expect(ids()[10]).toBe('-')
  expect(ids().at(-1)).toBe('k500')
  expect(sourceOf(player.current)?.item).toBe('k50')
  expect(player.positionMs).toBe(1234)
})

it('T15. Правка плейлиста во время первой проверки отменяет запоздалую выдачу', async () => {
  limited = true
  let ready!: (p: Playlist) => void
  vi.mocked(api.playlist).mockImplementationOnce(() => new Promise(resolve => { ready = resolve }))
  const pending = player.playList([entry(500)], 0, context)
  await player['refreshPlaylistAccess'](list)
  ready(full())
  await pending
  expect(player.current).toBeNull()
  expect(api.streamUrl).not.toHaveBeenCalled()
})

it('T10. Замена файла в сете привязана к исходному вхождению, в том числе после снимка', async () => {
  const replacement = playlistRow(entry(100), list, 'k501', 'sc:50')
  await player.playList([entry(50), replacement], 0, null)
  expect(saveOrigins(player.tracks)).toEqual([[1, 'sc:100', 'pl_test', 'k501', 'sc:50']])
  await change()
  expect(ids()).toEqual(['-'])
})

it('T10. В сете точечная вставка из списка не захватывает свободную одноимённую запись', async () => {
  limited = true
  await player.playList([entry(1), entry(50)], 0, 'party:favorites')
  await player.playNextFromMenu(playlistRow(entry(50), list))
  expect(ids()).toEqual(['-', 'k50', '-'])
  vi.mocked(api.playlist).mockResolvedValueOnce(full(rows.slice(50)))
  await player['refreshPlaylistAccess'](list)
  expect(ids()).toEqual(['-', '-'])
})

it('TRIAL12. Отмена касается только вставленных ID, даже после перестановки и новой копии', async () => {
  await player.playList([entry(2),entry(50)], 0, context)
  const before = player.entryIds.slice()
  let undo: (() => void) | undefined
  await player.addToQueue([playlistRow(entry(50), list),playlistRow(entry(501), list)], false, false, false, fn => undo = fn)
  expect(undo).toBeTypeOf('function')
  await player.addToQueue([playlistRow(entry(501), list)], false)
  const last = player.entryIds.at(-1)
  player.order = [0,3,1,4,2]
  undo!()
  expect(ids()).toEqual(['k2','k50','k501'])
  expect(player.entryIds).toEqual([...before,last])
  expect(player.current?.ref).toBe('sc:2')
  undo!()
  expect(player.entryIds).toEqual([...before,last])
})

it('TRIAL12. Не выдёргивает заигравшее вхождение и не переносит отмену на другую очередь', async () => {
  await player.playList([entry(1)], 0, context)
  let undo: (() => void) | undefined
  await player.addToQueue([entry(2),entry(3)], false, false, false, fn => undo = fn)
  await player.next()
  undo!()
  expect(player.current?.ref).toBe('sc:2')
  expect(player.tracks.map(t => t.ref)).toEqual(['sc:1','sc:2'])
  await player.addToQueue([entry(3)], false, false, false, fn => undo = fn)
  await player.playList([entry(2),entry(3)], 0, context)
  undo!()
  expect(ids()).toEqual(['k2','k3'])
})

it.each(['late', 'expired', 'paused', 'seek', 'reselect'])('TRIAL23. Офлайн-копия побеждает незавершённую смену источника (%s)', async scenario => {
  const { offline } = await import('../lib/offline.svelte')
  const was = { on: offline.on, refs: offline.refs }
  const a = deck()
  let finish!: (s: StreamUrl) => void
  let reject!: (e: Error) => void
  try {
    await player.playList([entry(14)], 0, context)
    player['audio'] = a
    player['decks'] = [a]
    player.playing = true
    const ref = player.current!.ref
    const requested = vi.mocked(api.streamUrl).mockClear()
    requested.mockImplementationOnce(() => new Promise((resolve, fail) => { finish = resolve; reject = fail }))
    requested.mockResolvedValueOnce({ ...stream('local'), quality: 'AAC · кэш',
      signal: { cached: true, service: 'ym', container: 'aac', requestedKbps: null, youtubeHigh: null } })
    const delayed = player.sourceChanged(ref)
    expect(requested).toHaveBeenCalledTimes(1)
    if (scenario === 'seek') player.seek(24500)
    if (scenario === 'paused') player.pause()
    if (scenario === 'reselect') {
      player.seek(24500)
      player.pause()
      await player.sourceChanged(ref)
    } else {
      offline.refs = new Set([ref])
      offline.on = true
      player['goOffline']()
    }
    await vi.advanceTimersByTimeAsync(1)
    if (scenario === 'expired') reject(new Error('410'))
    else finish(stream('old-cdn'))
    await delayed
    expect(requested).toHaveBeenCalledTimes(2)
    expect(a.src).toBe(stream('local').url)
    expect(player.quality).toBe('AAC · кэш')
    if (scenario === 'seek' || scenario === 'reselect') expect(player.positionMs).toBe(24500)
    expect(a.play).toHaveBeenCalledTimes(scenario === 'paused' || scenario === 'reselect' ? 0 : 1)
    expect(player.current?.ref).toBe(ref)
    expect(player.error).toBeFalsy()
  } finally {
    offline.on = was.on
    offline.refs = was.refs
  }
})
