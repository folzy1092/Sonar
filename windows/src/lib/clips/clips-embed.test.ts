import { describe, expect, it } from 'vitest'
import { serverClips, toCandidate } from './candidates'
import { scoreClip, type ClipCandidate, type ClipRecording } from './match'
import { commandMessage, embedUrl, lastingFailure, listeningMessage, parseYtMessage, ytFailure, YT_ORIGIN } from './yt-embed'

describe('ответ сервера → кандидаты', () => {
  const row = { id: 'clipAAAAAA1', title: 'Foo - Signals (Official Video)', channel: 'Synthetic label', duration_s: 205,
    category: '10', embeddable: true, syndicated: true }
  it('берёт только строки по договору', () => {
    expect(serverClips({ items: [row, { ...row, id: 'bad' }, { ...row, duration_s: 0 }, { ...row, title: 'x'.repeat(301) }, null] }))
      .toEqual([row])
    expect(serverClips(null)).toEqual([])
    expect(serverClips({ items: 'nope' })).toEqual([])
    expect(serverClips({ items: [{ ...row, embeddable: 'yes' }] })[0].embeddable).toBe(false)
  })
  it('вид ролика — по уликам самого ролика', () => {
    const rec: ClipRecording = { title: 'Signals', artist: 'Foo' }
    expect(toCandidate(row, rec).kind).toBe('music-video')
    expect(toCandidate({ ...row, title: 'Foo — Signals (официальный клип)' }, rec).kind).toBe('music-video')
    expect(toCandidate({ ...row, title: 'Foo — Signals [премьера клипа]' }, rec).kind).toBe('music-video')
    expect(toCandidate({ ...row, title: 'Foo — Signals клипы недели' }, rec).kind).toBe('unknown')
    expect(toCandidate({ ...row, title: 'Foo - Signals' }, rec).kind).toBe('unknown')
    expect(toCandidate({ ...row, title: 'Foo - Signals', channel: 'FooVEVO' }, rec)).toMatchObject({ kind: 'music-video', channelRole: 'verified-artist' })
    expect(toCandidate({ ...row, title: 'Foo - Signals', channel: 'FooVEVO', category: '24' }, rec).kind).toBe('unknown')
    expect(toCandidate({ ...row, channel: 'Foo - Topic' }, rec).kind).toBe('static-audio')
    expect(toCandidate({ ...row, duration_s: 45 }, rec).kind).toBe('short')
    expect(toCandidate({ ...row, title: 'Signals #shorts', duration_s: 120 }, rec).kind).toBe('short')
  })
})

describe('границы автозапуска 79 / 80 / 81 (100 × (0,6·T + 0,4·A))', () => {
  const base: ClipCandidate = { id: 'clipBOUND01', title: '', channel: 'Synthetic label', kind: 'music-video',
    embeddable: true, syndicated: true, durationSec: 200 }
  it('79 — не включается', () => {
    const title = 'abcdefghij'.repeat(6)
    const x = scoreClip({ title, artist: 'Pavel', artists: ['Pavel', 'Quinn'], durationMs: 200_000 },
      { ...base, title: title.slice(0, -1) + 'z', artists: ['Pavel'] })
    expect(x.title).toBeCloseTo(59 / 60, 6)
    expect(x.participants).toBe(0.5)
    expect(x.score).toBeCloseTo(79, 6)
    expect(x).toMatchObject({ eligible: false, reason: 'different-recording' })
  })
  it('80 — включается', () => {
    const x = scoreClip({ title: 'Signals', artist: 'Pavel', artists: ['Pavel', 'Quinn'], durationMs: 200_000 },
      { ...base, title: 'Signals', artists: ['Pavel'] })
    expect(x.score).toBeCloseTo(80, 6)
    expect(x.eligible).toBe(true)
  })
  it('81 — включается', () => {
    const x = scoreClip({ title: 'abcdefghijklmnopqrst', artist: 'Alpha', artists: ['Alpha', 'Bravo', 'Charlie', 'Delta'], durationMs: 200_000 },
      { ...base, title: 'abcdefghijklmnopqxyz', artists: ['Alpha', 'Bravo', 'Charlie'] })
    expect(x.title).toBeCloseTo(0.85, 6)
    expect(x.participants).toBe(0.75)
    expect(x.score).toBeCloseTo(81, 6)
    expect(x.eligible).toBe(true)
  })
})

describe('встройка YouTube', () => {
  it('адрес только для 11-значного ID, без автозапуска и с источником окна', () => {
    expect(embedUrl('../evil', 'http://tauri.localhost')).toBeUndefined()
    expect(embedUrl('clipAAAAAA1?x', 'http://tauri.localhost')).toBeUndefined()
    const url = new URL(embedUrl('clipAAAAAA1', 'http://tauri.localhost', 42.7)!)
    expect(url.origin).toBe(YT_ORIGIN)
    expect(url.pathname).toBe('/embed/clipAAAAAA1')
    expect(url.searchParams.get('enablejsapi')).toBe('1')
    expect(url.searchParams.get('autoplay')).toBe('0')
    expect(url.searchParams.get('origin')).toBe('http://tauri.localhost')
    expect(url.searchParams.get('start')).toBe('42')
    expect(url.searchParams.has('cc_load_policy')).toBe(false) // не включать CC вопреки настройке YouTube
    expect(parseYtMessage({event: 'onAutoplayBlocked'})).toEqual([{type:'blocked'}])
    expect(new URL(embedUrl('clipAAAAAA1', 'javascript:alert(1)')!).searchParams.has('origin')).toBe(false)
  })
  it('разбор сообщений плеера', () => {
    expect(parseYtMessage('{"event":"onReady"}')).toEqual([{ type: 'ready' }])
    expect(parseYtMessage({ event: 'onStateChange', info: 1 })).toEqual([{ type: 'state', state: 1 }])
    expect(parseYtMessage('{"event":"onError","info":150}')).toEqual([{ type: 'error', code: 150 }])
    expect(parseYtMessage({ event: 'infoDelivery', info: { currentTime: 12.5, playerState: 1 } })).toEqual([{ type: 'time', sec: 12.5 }])
    expect(parseYtMessage({ event: 'infoDelivery', info: { playerState: 0 } })).toEqual([{ type: 'state', state: 0 }])
    for (const junk of ['nope', '{', 42, null, { event: 'onError', info: 'x' }, 'x'.repeat(70_000)]) expect(parseYtMessage(junk)).toEqual([])
    expect(JSON.parse(listeningMessage(1))).toEqual({ event: 'listening', id: 1, channel: 'widget' })
    expect(JSON.parse(commandMessage(1, 'pauseVideo'))).toMatchObject({ event: 'command', func: 'pauseVideo', args: [] })
    // длительность — из сводки; нулевую (ролик ещё не загружен) не берём
    expect(parseYtMessage({ event: 'infoDelivery', info: { currentTime: 3, duration: 214.2 } }))
      .toEqual([{ type: 'time', sec: 3 }, { type: 'duration', sec: 214.2 }])
    expect(parseYtMessage({ event: 'initialDelivery', info: { duration: 0 } })).toEqual([])
    for (const event of ['initialDelivery', 'infoDelivery']) {
      expect(parseYtMessage({ event, info: { videoLoadedFraction: 0.41 } })).toEqual([{ type: 'buffered', fraction: 0.41 }])
      for (const bad of [null, '0.5', NaN, -1, 1.1])
        expect(parseYtMessage({ event, info: { videoLoadedFraction: bad } })).toEqual([])
    }
    expect(JSON.parse(commandMessage(2, 'seekTo', [61.5, true]))).toMatchObject({ func: 'seekTo', args: [61.5, true], id: 2 })
    expect(JSON.parse(commandMessage(2, 'setVolume', [36]))).toMatchObject({ func: 'setVolume', args: [36] })
  })
  it.each([[2, 'bad_request'], [5, 'player'], [100, 'unavailable'], [101, 'not_embeddable'], [150, 'not_embeddable'],
    [152, 'not_embeddable'], [153, 'identity'], [999, 'player']] as const)('ошибка %i → %s', (code, failure) => {
    expect(ytFailure(code)).toBe(failure)
  })
  it('запоминается только стойкая недоступность ролика', () => {
    expect(lastingFailure('unavailable')).toBe(true)
    expect(lastingFailure('not_embeddable')).toBe(true)
    expect(lastingFailure('identity')).toBe(false)
    expect(lastingFailure('timeout')).toBe(false)
  })
})
