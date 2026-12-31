import { describe, expect, it } from 'vitest'
import type { Track } from './api'
import { recordingGroups, mergeMore, mergeTracks, normalizeName, searchOrder, serviceOfRef, trackKey, upgradeCandidates, upgradeToPreferred, yandexSearchTracks } from './unified-search'

const tr = (ref: string, title: string, artist: string, duration_ms = 200_000): Track =>
  ({ ref, title, artist, artists: [], album: null, duration_ms, cover_url: null, url: null, explicit: false, available: true }) as Track

describe('unified search', () => {
  it('ставит предпочтительный сервис первым, остальные — по резерву', () => {
    expect(searchOrder('yt', ['ym', 'sc'])[0]).toBe('yt')
    expect(searchOrder('yt', ['ym', 'sc']).slice(1, 3)).toEqual(['ym', 'sc'])
    expect(searchOrder('nope', [])[0]).toBe('sc')
    expect(new Set(searchOrder('sc', ['sc', 'sc'])).size).toBe(searchOrder('sc', []).length)
  })

  it('нормализует названия', () => {
    expect(normalizeName('Ёлка (feat. Кто-то) ')).toBe('елка')
    expect(trackKey({ title: 'Song - Remix', artist: 'A, B' })).toBe(trackKey({ title: 'song  remix', artist: 'A & C' }))
  })

  it('склеивает один трек из разных сервисов, оставляя версию сервиса выше', () => {
    const merged = mergeTracks(
      {
        sc: [tr('sc:1', 'Song', 'Artist'), tr('sc:2', 'Other', 'X')],
        ym: [tr('ym:1', 'song (feat. Y)', 'Artist', 203_000), tr('ym:2', 'Only Yandex', 'Z')],
      },
      ['ym', 'sc'],
    )
    expect(merged.map((t) => t.ref)).toEqual(['ym:1', 'ym:2', 'sc:2'])
  })

  it('разная длительность — разные треки (live, extended)', () => {
    const merged = mergeTracks({ sc: [tr('sc:1', 'Song', 'A', 200_000)], ym: [tr('ym:1', 'Song', 'A', 400_000)] }, ['sc', 'ym'])
    expect(merged).toHaveLength(2)
  })

  it('сохраняет одноимённых артистов, удаляет повторы ref', () => {
    const a = (ref: string, name: string) => ({ ref, name, avatar_url: null, followers: null, url: null })
    const m = mergeMore(
      { sc: { artists: [a('sca:1', 'Artist'), a('sca:2', 'Artist'), a('sca:1', 'Alias')], albums: [], playlists: [] }, ym: { artists: [a('yma:1', 'artist'), a('yma:2', 'B')], albums: [], playlists: [] } },
      ['ym', 'sc'],
    )
    expect(m.artists.map((x) => x.ref)).toEqual(['yma:1', 'yma:2', 'sca:1', 'sca:2'])
  })

  it('узнаёт сервис по ref', () => {
    expect(serviceOfRef('ym:5')).toBe('ym')
    expect(serviceOfRef('???:1')).toBeNull()
  })

  describe('подмена версией приоритетного сервиса', () => {
    it('трек только в SoundCloud — кандидатов нет, выдача не меняется', () => {
      const results = [tr('sc:1', 'Song', 'A'), tr('sc:2', 'Other', 'B')]
      expect(upgradeCandidates(results, 'sc')).toEqual([])
      expect(upgradeToPreferred(results, {})).toEqual(results)
    })

    it('трек есть в Spotify и Яндексе, SC-двойник найден — строка заменена на том же месте', () => {
      const results = mergeTracks(
        { ym: [tr('ym:1', 'Song', 'A'), tr('ym:2', 'Two', 'B')], sp: [tr('sp:1', 'Song', 'A'), tr('sp:3', 'Three', 'C')] },
        ['sc', 'ym', 'sp'],
      )
      expect(results.map((t) => t.ref)).toEqual(['ym:1', 'ym:2', 'sp:3'])
      const twin = tr('sc:9', 'Song', 'A')
      const out = upgradeToPreferred(results, { 'ym:1': twin })
      expect(out.map((t) => t.ref)).toEqual(['sc:9', 'ym:2', 'sp:3'])
      expect(out[0]).toBe(twin)
      expect(results.map((t) => t.ref)).toEqual(['ym:1', 'ym:2', 'sp:3'])
    })

    it('двойник уже есть в выдаче — строка убирается, без дубля', () => {
      const results = [tr('ym:1', 'Song', 'A'), tr('ym:2', 'Two', 'B'), tr('sc:9', 'Song', 'A', 260_000)]
      const out = upgradeToPreferred(results, { 'ym:1': tr('sc:9', 'Song', 'A', 260_000) })
      expect(out.map((t) => t.ref)).toEqual(['ym:2', 'sc:9'])
      const dup = upgradeToPreferred([tr('ym:1', 'S', 'A'), tr('sp:1', 'S', 'A')], { 'ym:1': tr('sc:9', 'S', 'A'), 'sp:1': tr('sc:9', 'S', 'A') })
      expect(dup.map((t) => t.ref)).toEqual(['sc:9'])
    })

    it('одноимённые треки разных артистов не склеиваются и меняются только по точному ref', () => {
      const a = tr('ym:1', 'Intro', 'Артист А')
      const b = tr('sp:1', 'Intro', 'Артист Б')
      const merged = mergeTracks({ ym: [a], sp: [b] }, ['ym', 'sp'])
      expect(merged.map((t) => t.ref)).toEqual(['ym:1', 'sp:1'])
      const out = upgradeToPreferred(merged, { 'ym:1': tr('sc:5', 'Intro', 'Артист А') })
      expect(out.map((t) => t.ref)).toEqual(['sc:5', 'sp:1'])
      expect(upgradeToPreferred(merged, { 'ym:2': tr('sc:5', 'Intro', 'Артист А'), constructor: tr('sc:6', 'x', 'y') })).toEqual(merged)
    })

    it('кандидатов не больше пяти, свой сервис и локальные пропускаются', () => {
      const results = [
        tr('sc:0', 'Own', 'A'),
        tr('local:1', 'File', 'A'),
        ...Array.from({ length: 8 }, (_, i) => tr(`ym:${i}`, `T${i}`, 'A')),
      ]
      const got = upgradeCandidates(results, 'sc')
      expect(got.map((t) => t.ref)).toEqual(['ym:0', 'ym:1', 'ym:2', 'ym:3', 'ym:4'])
    })
  })
})

it('три источника одной записи сохраняют ref, год, ремикс и неизвестная длина остаются отдельно', () => {
  const rows = [
    tr('sc:1', 'cachalot', 'onda andar'), tr('ym:2', 'Cachalot', 'Onda Andar', 201000),
    tr('sp:3', 'cachalot', 'onda andar'), tr('sc:4', 'cachalot #2016', 'onda andar'),
    tr('sc:5', 'cachalot (remix)', 'onda andar'), tr('yt:6', 'cachalot', 'onda andar', 0),
    tr('sc:7', 'cachalot', 'onda andar'),
  ]
  const groups = recordingGroups(rows, ['ym', 'sc', 'sp', 'yt'])
  expect(groups.map(g => g.map(t => t.ref))).toEqual([['ym:2', 'sc:1', 'sp:3'], ['sc:4'], ['sc:5'], ['yt:6'], ['sc:7']])
})

describe('K06 • порядок после объединения и предпочтительного сервиса', () => {
  it('точное название в другом сервисе выше близкого, при равных именах предпочитаем свой сервис', () => {
    const tracks = mergeTracks({
      sc: [tr('sc:1', 'Звезда 2026', 'А'), tr('sc:2', 'Звезда', 'Б')],
      ym: [tr('ym:3', 'Звезда', 'В')],
    }, ['sc','ym'], 'звезда')
    expect(tracks.map(t=>t.ref)).toEqual(['sc:2', 'ym:3', 'sc:1'])
    expect(upgradeToPreferred(tracks, { 'ym:3':tr('sc:4','Звезда 2016','В') }, 'звезда')).toEqual(tracks)
  })
})

it('K06 · точное имя сохраняется при склейке с вариантом feat и последующей подмене', () => {
  const preferred = tr('sc:1', 'Север (feat. Маяк)', 'Север')
  const original = tr('ym:1', 'Север', 'Север')
  const tracks = { sc: [preferred], ym: [original] }
  expect(mergeTracks(tracks, ['sc', 'ym'], 'север')).toEqual([original])
  expect(mergeTracks(tracks, ['sc', 'ym'], 'маяк')).toEqual([preferred])
  expect(mergeTracks(tracks, ['sc', 'ym'])).toEqual([preferred])
  expect(upgradeToPreferred([original], { 'ym:1': preferred }, 'север')).toEqual([original])
})

it('Yandex censor search preference preserves other providers, duplicates and deliberate version search', () => {
  const marked = { ...tr('ym:1', 'A', 'B'), explicit: true }
  const unmarked = tr('ym:2', 'A', 'B')
  const other = { ...tr('sc:1', 'A', 'B'), explicit: true }
  const rows = [marked, unmarked, other, marked]
  expect(yandexSearchTracks(rows, false, false, false)).toBe(rows)
  expect(yandexSearchTracks(rows, true, false, false)).toEqual([unmarked, other])
  expect(yandexSearchTracks(rows, true, true, false)).toBe(rows)
  expect(yandexSearchTracks(rows, true, false, true)).toBe(rows)
})
