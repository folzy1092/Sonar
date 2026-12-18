import { describe, expect, it } from 'vitest'
import { rankClips, scoreClip, type ClipCandidate, type ClipRecording } from './match'
import { clipChoices, rememberClip, readClipMemory } from './memory'

const owner: ClipRecording = { title: 'NAME (feat. OBLADAET)', artist: 'ICEGERGERT', durationMs: 164_000 }
const candidate: ClipCandidate = { id: 'SONARqa0001', title: 'OBLADAET, ICEGERGERT — NAME', channel: 'Synthetic label',
  kind: 'music-video', embeddable: true, syndicated: true, durationSec: 198 }
const score = (title: string, extra: Partial<ClipCandidate> = {}) => scoreClip(owner, { ...candidate, title, ...extra })
describe('§3 — кандидаты оцениваются отдельно от доступности видео', () => {
  it('пара владельца: перестановка, ft., необычные пробелы, кавычки и длинное интро', () => {
    for (const title of [candidate.title, 'ＩＣＥＧＥＲＧＥＲＴ feat. OBLADAET — «NAME» (Official Music Video)',
      'ICEGERGERT × OBLADAET – NAME [премьера клипа]', 'NAME — OBLADAET, ICEGERGERT', 'OBLADAET, ICEGERGERT — NAME']) {
      const x = score(title)
      expect(x, title).toMatchObject({ title: 1, participants: 1, primary: true, score: 100, eligible: true })
      expect(x.candidate.title).toBe(title)
    }
  })
  it('отделяет структурированных участников и непроверенного загрузившего', () => {
    expect(score('NAME', { artists: ['OBLADAET', 'ICEGERGERT'] }).eligible).toBe(true)
    expect(score('NAME', { channel: 'ICEGERGERT', channelRole: 'verified-artist' }).eligible).toBe(false)
    expect(score('OBLADAET — NAME').primary).toBe(false)
    expect(score('ICEGERGERT — NAME').score).toBe(80)
  })
  it('короткое название должно совпадать точно; чужие одноимённые треки не включаются', () => {
    expect(score('OBLADAET, ICEGERGERT — NANE').eligible).toBe(false)
    expect(score('Some other artist — NAME').eligible).toBe(false)
    expect(score('NAME — NAMES').eligible).toBe(false)
  })
  it.each(['cover', 'Live at Studio', 'Other DJ Remix', 'sped up', 'slowed + reverb', 'Karaoke', 'Lyric Video',
    'official visualizer', 'fan edit', 'Shorts', 'Official Audio'])('отсекает альтернативу оригиналу: %s', tag => {
    expect(score(candidate.title + ' (' + tag + ')').reason).toBe('variant')
  })
  it('версия допустима для той же версии, не для другого ремикса', () => {
    const source = { ...owner, title: 'NAME (feat. OBLADAET) [First DJ Remix]' }
    expect(scoreClip(source, { ...candidate, title: candidate.title + ' (First DJ Remix)' }).eligible).toBe(true)
    expect(scoreClip(source, { ...candidate, title: candidate.title + ' (Second DJ Remix)' }).eligible).toBe(false)
  })
  it('не делит группу с & без подтверждения, но распознаёт указанную коллаборацию', () => {
    const band = { title: 'Signals', artist: 'Foo & Bar', artists: ['Foo & Bar'] }
    expect(scoreClip(band, { ...candidate, title: 'Foo & Bar - Signals' }).eligible).toBe(true)
    expect(scoreClip(band, { ...candidate, title: 'Foo - Signals' }).eligible).toBe(false)
    expect(score('OBLADAET & ICEGERGERT — NAME').eligible).toBe(true)
  })
  it('статичный звук, Shorts, запрет сервиса или неустановленный вид видео не равны клипу', () => {
    for (const kind of ['short', 'static-audio', 'unknown'] as const) expect(score(candidate.title, { kind }).eligible).toBe(false)
    expect(score(candidate.title, { embeddable: false }).reason).toBe('unavailable')
    expect(score(candidate.title, { syndicated: undefined }).reason).toBe('unconfirmed')
    expect(score(candidate.title, { durationSec: 20 }).reason).toBe('duration')
  })
  it('не вырезает буквальное имя композиции Live, Cover или Remix из названия ролика', () => {
    for (const title of ['Live', 'Cover', 'Remix']) {
      expect(scoreClip({ title, artist: 'Example' }, { ...candidate, title: 'Example - ' + title }).eligible).toBe(true)
    }
  })
  it('не принимает длинные названия с одинаковым префиксом или неверным окончанием', () => {
    const prefix = 'abcdefghij '.repeat(20)
    expect(scoreClip({ title: prefix + 'First', artist: 'Example' }, {
      ...candidate, title: prefix + 'Second', artists: ['Example'],
    }).eligible).toBe(false)
  })
  it('одинаково убедительные разные ID показываются для выбора; канал только для приоритета, не балл', () => {
    const label = { ...candidate, id: 'SONARqa0002', channelRole: 'verified-label' as const }
    const result = rankClips(owner, [candidate, candidate, label])
    expect(result.kind).toBe('choose')
    if (result.kind === 'choose') expect(result.matches.map(s => s.candidate.id)).toEqual([label.id, candidate.id])
    expect(rankClips(owner, [candidate, label], new Set([label.id])).kind).toBe('auto')
    expect(rankClips(owner, [{ ...candidate, kind: 'unknown' }]).kind).toBe('manual')
  })
})
describe('привязки только для конкретного публичного ref', () => {
  const now = 100_000, id = candidate.id, ref = 'sc:100', day = 86_400_000
  it('запоминает выбор, отклонение и отказ сервиса; другой ref независим', () => {
    let store = rememberClip(null, ref, id, 'choose', now)
    expect(clipChoices(store, ref, now).selected).toBe(id)
    store = rememberClip(store, ref, id, 'reject', now)
    store = rememberClip(store, ref, id, 'unavailable', now)
    expect(clipChoices(store, ref, now + day)).toEqual({ selected: undefined, excluded: new Set([id]) })
    expect(clipChoices(store, 'sc:200', now).excluded.size).toBe(0)
    store = rememberClip(store, ref, id, 'choose', now)
    expect(clipChoices(store, ref, now).selected).toBe(id)
    expect(readClipMemory(store, now + 30 * day).entries).toEqual([])
  })
  it('не принимает путь к файлу, чужой ref, мусор и просроченные значения', () => {
    expect(rememberClip(null, 'local:/secret', id, 'choose', now).entries).toEqual([])
    expect(rememberClip(null, ref, 'bad', 'choose', now).entries).toEqual([])
    expect(readClipMemory({ v: 2, entries: [] }, now).entries).toEqual([])
    const store = rememberClip(null, ref, id, 'unavailable', now)
    expect(clipChoices(store, ref, now + day).excluded.size).toBe(0)
  })
})
