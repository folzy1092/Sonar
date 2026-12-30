import { describe, expect, it } from 'vitest'
import type { Track } from './api'
import { dailyCapsule, dailyCapsuleWithReserve } from './daily-capsule'
import {
  artistsPreview,
  baselineCapsuleDiscoveries,
  capsuleDiscoveries,
  cleanSimilar,
  curatedMix,
  dayKey,
  dedupe,
  interleave,
  isFresh,
  isMixId,
  limitPerArtist,
  matchTracks,
  mixSeeds,
  normName,
  parseSeed,
  pickFromPools,
  pickWithReasons,
  preferDifferentPreview,
  cleanPool,
  readCache,
  seedArtists,
  similarRow,
} from './home-mixes'

function tr(ref: string, artist: string, extra: Partial<Track> = {}): Track {
  return {
    ref,
    title: `t-${ref}`,
    artist,
    artists: [{ ref: `a:${artist}`, name: artist, avatar_url: null }],
    album: null,
    duration_ms: 1000,
    cover_url: `c-${ref}`,
    url: null,
    explicit: false,
    available: true,
    ...extra,
  }
}

describe('normName', () => {
  it('без регистра, лишних пробелов и ё', () => {
    expect(normName('  Пётр   Налич ')).toBe('петр налич')
  })
})

describe('dedupe', () => {
  it('убирает повтор ref и тот же трек с другого сервиса', () => {
    const a = tr('sc:1', 'X')
    const b = tr('ym:9', 'x', { title: 't-sc:1' })
    expect(dedupe([a, a, b, tr('sc:2', 'X')]).map((t) => t.ref)).toEqual(['sc:1', 'sc:2'])
  })
})

describe('limitPerArtist', () => {
  it('не больше N треков одного исполнителя, порядок сохраняется', () => {
    const list = [tr('1', 'A'), tr('2', 'A'), tr('3', 'B'), tr('4', 'A')]
    expect(limitPerArtist(list, 2).map((t) => t.ref)).toEqual(['1', '2', '3'])
    expect(limitPerArtist(list, 1).map((t) => t.ref)).toEqual(['1', '3'])
  })
})

describe('isFresh', () => {
  it('только при известном и малом счётчике', () => {
    expect(isFresh(tr('1', 'A', { plays: 1200 }))).toBe(true)
    expect(isFresh(tr('2', 'A', { plays: 2_000_000 }))).toBe(false)
    expect(isFresh(tr('3', 'A'))).toBe(false)
  })
  it('хвост на десяток прослушиваний — не «малоизвестный», а мусор', () => {
    expect(isFresh(tr('1', 'A', { plays: 7 }))).toBe(false)
    expect(isFresh(tr('2', 'A', { plays: 999 }))).toBe(false)
  })
})

describe('pickFromPools', () => {
  it('отсекает знакомых исполнителей, исключённые refs и недоступные треки', () => {
    const pools = [[tr('1', 'Known'), tr('2', 'New'), tr('3', 'Other', { available: false }), tr('4', 'Third')]]
    const out = pickFromPools(pools, { known: ['known'], exclude: ['4'] })
    expect(out.map((t) => t.ref)).toEqual(['2'])
  })

  it('выше — те, кого советуют несколько затравок', () => {
    const shared = tr('s', 'Shared')
    const pools = [
      [tr('a', 'A'), shared],
      [tr('b', 'B'), shared],
    ]
    expect(pickFromPools(pools)[0].ref).toBe('s')
  })

  it('соседи любимых по related поднимаются выше', () => {
    const pools = [[tr('a', 'A'), tr('b', 'B'), tr('n', 'Neighbour')]]
    const related = (name: string) => (name === 'Fav' ? ['neighbour'] : [])
    expect(pickFromPools(pools, { taste: ['Fav'], related })[0].ref).toBe('n')
    // без хука порядок как в пуле
    expect(pickFromPools(pools)[0].ref).toBe('a')
  })

  it('ограничение на исполнителя, фильтр и длина', () => {
    const pools = [[tr('1', 'A', { plays: 1500 }), tr('2', 'A', { plays: 1500 }), tr('3', 'A', { plays: 1500 }), tr('4', 'B'), tr('5', 'C', { plays: 5000 })]]
    const out = pickFromPools(pools, { maxPerArtist: 1, filter: (t) => isFresh(t) })
    expect(out.map((t) => t.ref)).toEqual(['1', '5'])
    expect(pickFromPools(pools, { limit: 2 })).toHaveLength(2)
  })
})

describe('pickFromPools: случайные советы', () => {
  it('исполнителя, которого советует одна затравка, нет, если надёжных хватает', () => {
    // 6 затравок, у каждой — 8 общих исполнителей и свой «случайный»
    const shared = Array.from({ length: 8 }, (_, i) => `Shared${i}`)
    const pools = Array.from({ length: 6 }, (_, p) => [
      tr(`odd${p}`, `Odd${p}`),
      ...shared.map((a) => tr(`${a}-${p}`, a)),
    ])
    const out = pickFromPools(pools)
    expect(out.some((t) => t.artist.startsWith('Odd'))).toBe(false)
    expect(out.length).toBeGreaterThanOrEqual(12)
  })

  it('надёжных мало — одиночки идут добором после надёжных', () => {
    const pools = [
      [tr('x', 'Once'), tr('s1', 'Shared')],
      [tr('s2', 'Shared'), tr('y', 'Twice')],
    ]
    const out = pickFromPools(pools)
    expect(out.slice(0, 2).map((t) => t.artist)).toEqual(['Shared', 'Shared'])
    expect(out.map((t) => t.ref)).toContain('x')
  })
})

describe('pickWithReasons', () => {
  it('fill: false — одиночные советы не добираются, даже если надёжных мало', () => {
    const pools = [
      [tr('x', 'Once'), tr('s1', 'Shared')],
      [tr('s2', 'Shared'), tr('y', 'Twice')],
    ]
    const out = pickWithReasons(pools, { fill: false })
    expect(out.map((p) => p.track.artist)).toEqual(['Shared', 'Shared'])
  })

  it('причина: какие затравки советуют и чей сосед по карте', () => {
    const pools = [
      [tr('s1', 'Shared'), tr('n', 'Neighbour')],
      [tr('s2', 'Shared')],
    ]
    const related = (name: string) => (name === 'Fav' ? ['Neighbour'] : [])
    const out = pickWithReasons(pools, { taste: ['Fav'], related, seedLabels: ['Seed A', 'Seed B'], fill: false })
    const byRef = Object.fromEntries(out.map((p) => [p.track.ref, p.why]))
    expect(byRef.s1).toEqual({ seeds: ['Seed A', 'Seed B'], near: null })
    expect(byRef.n).toEqual({ seeds: ['Seed A'], near: 'Fav' })
  })
})

describe('cleanPool', () => {
  it('выкидывает хвост почти без прослушиваний и не добирает его обратно', () => {
    const pool = [tr('1', 'A', { plays: 30_000 }), tr('2', 'B', { plays: 20_000 }), tr('3', 'C', { plays: 40_000 }), tr('4', 'D', { plays: 7 })]
    expect(cleanPool(pool).map((t) => t.ref)).toEqual(['1', '2', '3'])
  })
})

describe('artistsPreview', () => {
  it('2–3 исполнителя по частоте и «и ещё N»', () => {
    const list = [tr('1', 'A'), tr('2', 'B'), tr('3', 'B'), tr('4', 'C'), tr('5', 'D'), tr('6', 'E')]
    const p = artistsPreview(list, 3)
    expect(p.shown.map((a) => a.name)).toEqual(['B', 'A', 'C'])
    expect(p.more).toBe(2)
  })

  it('мало исполнителей — без «и ещё»', () => {
    expect(artistsPreview([tr('1', 'A')]).more).toBe(0)
  })

  it('берёт вариант с аватаркой и строку artist, если списка нет', () => {
    const a = tr('1', 'A')
    const b = { ...tr('2', 'A'), artists: [{ ref: 'a:A', name: 'A', avatar_url: 'img' }] }
    const bare = { ...tr('3', 'Solo'), artists: [] }
    const p = artistsPreview([a, b, bare])
    expect(p.shown[0].avatar_url).toBe('img')
    expect(p.shown[1].name).toBe('Solo')
  })
})

describe('interleave', () => {
  it('по одному из каждого пула', () => {
    expect(interleave([[1, 2, 3], [4], [5, 6]])).toEqual([1, 4, 5, 2, 6, 3])
  })
})

describe('seedArtists', () => {
  it('разные исполнители из недавнего', () => {
    const out = seedArtists([tr('1', 'A'), tr('2', 'a'), tr('3', 'B'), tr('4', 'C'), tr('5', 'D')], 3)
    expect(out.map((x) => x.artist.name)).toEqual(['A', 'B', 'C'])
    expect(out[0].track.ref).toBe('1')
  })
})

describe('similarRow', () => {
  it('вперемешку из пулов, без слышанного, дублей и лишнего от одного исполнителя', () => {
    const pools = [
      [tr('1', 'A'), tr('2', 'A'), tr('3', 'A')],
      [tr('4', 'B'), tr('1', 'A'), tr('5', 'B', { available: false })],
    ]
    expect(similarRow(pools, ['4']).map((t) => t.ref)).toEqual(['1', '2'])
    expect(similarRow(pools, [], 2).map((t) => t.ref)).toEqual(['1', '4'])
  })

  it('соседи по карте исполнителей — первыми, порядок внутри тот же', () => {
    const pools = [[tr('1', 'A'), tr('2', 'C')], [tr('3', 'B'), tr('4', 'C')]]
    expect(similarRow(pools, [], 10, ['c']).map((t) => t.ref)).toEqual(['2', '4', '1', '3'])
  })
})

describe('matchTracks', () => {
  it('без запроса — все без повторов, с запросом — по названию и исполнителю', () => {
    const list = [tr('1', 'Ёлка'), tr('1', 'Ёлка'), tr('2', 'Other'), tr('3', 'Third', { title: 'Елочка' })]
    expect(matchTracks(list, '').map((t) => t.ref)).toEqual(['1', '2', '3'])
    expect(matchTracks(list, 'ёл').map((t) => t.ref)).toEqual(['1', '3'])
    expect(matchTracks(list, '', 1)).toHaveLength(1)
  })
})

describe('parseSeed', () => {
  it('битое значение — null', () => {
    expect(parseSeed(null)).toBeNull()
    expect(parseSeed('x')).toBeNull()
    expect(parseSeed({ ref: '', title: 'a' })).toBeNull()
  })
  it('нормальное — как есть', () => {
    expect(parseSeed({ ref: 'sc:1', title: 'T', artist: 'A', cover_url: 5 })).toEqual({ ref: 'sc:1', title: 'T', artist: 'A', cover_url: null })
  })
})

describe('isMixId', () => {
  it('знает свои подборки', () => {
    expect(isMixId('fresh')).toBe(true)
    expect(isMixId('wave')).toBe(false)
  })
})

describe('кэш на день', () => {
  const now = new Date(2026, 10, 18, 15)
  it('ключ дня — местная дата', () => {
    expect(dayKey(now)).toBe('2026-11-18')
  })
  it('сегодняшний кэш читается, вчерашний и битый — нет', () => {
    const raw = JSON.stringify({ day: '2026-11-18', seed: 'sc:1', new: [tr('1', 'A'), { bad: 1 }], fresh: [], like: 'x' })
    const c = readCache(raw, now)
    expect(c?.new.map((t) => t.ref)).toEqual(['1'])
    expect(c?.like).toEqual([])
    expect(c?.why).toEqual({})
    expect(c?.capsuleReserve).toEqual([])
    expect(readCache(JSON.stringify({ day: "2026-11-18", capsuleReserve: [tr("reserve", "R")] }), now)?.capsuleReserve?.map(t => t.ref)).toEqual(["reserve"])
    expect(readCache(raw, new Date(2026, 10, 19, 1))).toBeNull()
    expect(readCache('{oops', now)).toBeNull()
    expect(readCache(null, now)).toBeNull()
  })
})

describe('cleanSimilar', () => {
  const pop = (ref: string, plays: number, extra: Partial<Track> = {}) => tr(ref, `A${ref}`, { plays, duration_ms: 180_000, ...extra })

  it('склеивает перезаливы: то же название и длина ±2 с у разных исполнителей — остаётся первый', () => {
    const list = [
      pop('1', 900_000),
      tr('2', 'The Groove', { title: "Don't Look Any Further", duration_ms: 169_000, plays: 50_000 }),
      tr('3', 'Playerism', { title: "don't look  any further", duration_ms: 170_500, plays: 60_000 }),
      tr('4', 'Other', { title: "Don't Look Any Further", duration_ms: 240_000, plays: 70_000 }),
    ]
    expect(cleanSimilar(list, 0).map((t) => t.ref)).toEqual(['1', '2', '4'])
  })

  it('длину 0 не считает совпадением — без длины перезалив не угадать', () => {
    const list = [tr('1', 'X', { title: 'Song', duration_ms: 0 }), tr('2', 'Y', { title: 'Song', duration_ms: 0 })]
    expect(cleanSimilar(list, 0)).toHaveLength(2)
  })

  it('выкидывает почти не слушанное на фоне подборки, порядок сохраняет', () => {
    const list = [pop('1', 1_700_000), pop('2', 77_000), pop('3', 15), pop('4', 421_000), pop('5', 31), pop('6', 160_000)]
    expect(cleanSimilar(list, 0).map((t) => t.ref)).toEqual(['1', '2', '4', '6'])
  })

  it('треки без счётчика (Яндекс) не трогает', () => {
    const list = [pop('1', 500_000), pop('2', 400_000), tr('ym:3', 'Y', { title: 'ya', plays: undefined }), pop('4', 12)]
    expect(cleanSimilar(list, 0).map((t) => t.ref)).toEqual(['1', '2', 'ym:3'])
  })

  it('мало осталось — добирает лучшими из выкинутых, а не пустеет', () => {
    const list = [pop('1', 1_000_000), pop('2', 10), pop('3', 40), pop('4', 25)]
    expect(cleanSimilar(list, 3).map((t) => t.ref)).toEqual(['1', '3', '4'])
  })

  it('нишевая подборка, где у всех мало прослушиваний, остаётся целой', () => {
    const list = [pop('1', 300), pop('2', 150), pop('3', 220)]
    expect(cleanSimilar(list, 0).map((t) => t.ref)).toEqual(['1', '2', '3'])
  })
})


describe('30 real tracks in Windows Home listening collections', () => {
  it('fills only the available distinct 30, chooses a preferred copy and spreads 15 artists', () => {
    const pool = Array.from({ length: 16 }, (_, n) => [
      tr(`sc:${n}a`, `Artist ${n}`, { title: `First song ${n}` }),
      tr(`sc:${n}b`, `Artist ${n}`, { title: `Second song ${n}` }),
    ]).flat()
    const picked = curatedMix([
      ...pool, tr('ym:1', 'Artist 0', { title: 'First song 0' }),
      tr('sc:unplayable', 'Unplayable', { available: false }),
    ], 'ym')
    expect(picked).toHaveLength(30)
    expect(picked[0].ref).toBe('ym:1')
    expect(new Set(picked.map(t => t.ref)).size).toBe(30)
    expect(picked.slice(0, 16).map(t => t.artist)).toHaveLength(16)
    expect(new Set(picked.slice(0, 16).map(t => t.artist)).size).toBe(16)
    expect(picked.some(t => t.ref === 'sc:0a' || t.ref === 'sc:unplayable')).toBe(false)
    expect(curatedMix([pool[0], pool[0]], 'ym')).toEqual([pool[0]])
  })

  it('uses weaker evidence only for New, not for fresh trusted picks', () => {
    const reliable = Array.from({ length: 8 }, (_, n) => tr(`ym:${n}`, `Familiar seed neighbour ${n}`))
    const weak = Array.from({ length: 30 }, (_, n) => tr(`sc:${n}`, `New artist ${n}`))
    const lists = [reliable, [...reliable, ...weak]]
    const normal = pickFromPools(lists, { fillToLimit: true, preferSource: 'sc' })
    expect(normal).toHaveLength(30)
    expect(normal.slice(0, 8)).toEqual(reliable)
    expect(normal.slice(8)).toEqual(weak.slice(0, 22))
    expect(pickFromPools(lists, { fill: false, preferSource: 'sc' })).toEqual(reliable)
  })

  it('gives the second catalog an independent recommendation seed', () => {
    const preferred = Array.from({ length: 12 }, (_, n) => tr(`sc:${n}`, `Listener artist ${n}`))
    const other = tr('ym:42', 'Other seed')
    expect(mixSeeds([...preferred, other], 'sc', 4).map(t => t.ref)).toEqual(['sc:0', 'ym:42', 'sc:1', 'sc:2'])
  })
})


describe('Fresh discovery preview diversity', () => {
  it('moves nearby alternative recordings forward without changing membership or source ref', () => {
    const previous = Array.from({length: 10}, (_, i) => tr(`sc:${i}`, `A${i}`))
    const alternatives = Array.from({length: 10}, (_, i) => tr(`sc:${i+10}`, `A${i+10}`))
    const tracks = previous.flatMap((t, i) => [t, alternatives[i]])
    const result = preferDifferentPreview(tracks, previous)
    const overlaps = (rows: Track[]) => rows.slice(0,10).filter(t => previous.some(p => p.ref === t.ref)).length
    expect(overlaps(tracks)).toBe(5)
    expect(overlaps(result)).toBe(3)
    expect(result.map(t => t.ref).sort()).toEqual(tracks.map(t => t.ref).sort())
    expect(preferDifferentPreview(tracks, previous)).toEqual(result)
    expect(tracks[0]).toBe(previous[0])
  })
  it('uses matching metadata as a soft hint while preserving different versions and sparse lists', () => {
    const original = tr('sc:1', 'A', {title:'Song', duration_ms:120000})
    const copy = tr('ym:2','A',{title:'SONG', duration_ms:121000})
    const live = tr('ym:3','A',{title:'Song live', duration_ms:121000})
    const other = tr('ym:4','B',{title:'Song', duration_ms:121000})
    expect(preferDifferentPreview([copy, live, other], [original])).toEqual([live,other,copy])
    expect(preferDifferentPreview([copy],[original])).toEqual([copy])
    const unknown = {...copy, duration_ms:0}
    expect(preferDifferentPreview([unknown,live],[original])).toEqual([unknown,live])
  })
})


describe('real discovery membership diversity', () => {
  const eligible = Array.from({length: 50}, (_, i) => tr(`sc:${i}`, `A${i}`, {plays: 2500, duration_ms: 120000}))
  const weak = tr('weak', 'Weak', {plays: 2500})
  const forbidden = tr('forbidden', 'Forbidden', {plays: 2500, available: false})
  const pools = [[...eligible, forbidden], [...eligible, forbidden, weak]]
  const common = {fill: false, preferSource: 'sc' as const, seedLabels: ['seed A', 'seed B']}
  it('uses the same reliable pool to choose different actual members, not merely reorder', () => {
    const first = pickFromPools(pools, common)
    const before = pickFromPools(pools, common)
    const after = pickWithReasons(pools, {...common, avoidOverlap: first})
    const overlap = (rows: Track[]) => rows.filter(t => first.some(p => p.ref === t.ref)).length
    expect(overlap(before)).toBe(30)
    expect(overlap(after.map(p => p.track))).toBe(10)
    expect(after).toHaveLength(30)
    expect(after.every(p => p.track.available && p.track.ref !== weak.ref && p.why.seeds.length === 2)).toBe(true)
    expect(pickWithReasons(pools, {...common, avoidOverlap: first})).toEqual(after)
    const sparse = eligible.slice(0, 3)
    expect(pickFromPools([sparse,sparse], {...common, avoidOverlap:sparse})).toEqual(sparse)
  })
  it('reserves six real unused strong artists for Capsule only when they exist; otherwise keeps the old pool', () => {
    const first = eligible.slice(0, 20)
    const fresh = eligible.slice(20, 40)
    const six = eligible.slice(40, 46)
    const why = Object.fromEntries(six.map(t => [t.ref, {near:'Favorite', seeds:['seed A','seed B']}]))
    expect(capsuleDiscoveries(first, [...first,...six], [...first,...fresh], why)).toEqual(six)
    const stale = Array.from({length: 6}, (_, i) => tr(`stale:${i}`, `Stale ${i}`))
    const pool = Array.from({length: 3}, (_, i) => tr(`pool:${i}`, `Pool ${i}`))
    const input = {day:'2026-12-30', stale, near:baselineCapsuleDiscoveries(first, why), pool, never:[]}
    const capsule = (near: Track[]) => dailyCapsule({...input, near})
    const before = dailyCapsule(input), after = dailyCapsuleWithReserve(input, capsuleDiscoveries(first, six, [...first,...fresh], why))
    const countOverlap = (rows: ReturnType<typeof capsule>) => rows.filter(x => first.some(t => t.ref === x.track.ref)).length
    expect(countOverlap(before)).toBe(6)
    expect(countOverlap(after)).toBe(0)
    expect(after.map(x => x.slot)).toEqual(before.map(x => x.slot))
    expect(after.filter(x => x.slot === 'stale').map(x => x.track.ref).sort()).toEqual(stale.map(t => t.ref).sort())
    expect(after.filter(x => x.slot === 'random').map(x => x.track.ref).sort()).toEqual(pool.map(t => t.ref).sort())
    expect(capsule(six)).toEqual(after)
    const mapped = Object.fromEntries(first.slice(0,6).map(t => [t.ref, {near:'Favorite', seeds:['seed A','seed B']}]))
    expect(capsuleDiscoveries(first, six, [...first,...fresh], mapped)).toEqual([])
    expect(baselineCapsuleDiscoveries(first, mapped)).toEqual(first.slice(0,6))
    expect(capsuleDiscoveries(first, six.slice(0,5), [...first,...fresh], why)).toEqual([])
    expect(capsuleDiscoveries(first, six.map(t=>({...t, artist:'One', artists:[{ref:'a:one',name:'One',avatar_url:null}]})), [...first,...fresh], why)).toEqual([])
    const thirty = eligible.slice(0,30)
    const sparse = {...input, stale:[], pool:[], near:thirty}
    const sparseBefore = dailyCapsule(sparse)
    const sparseReserve = capsuleDiscoveries(thirty, six, thirty, why)
    expect(dailyCapsule({...sparse, near:sparseReserve})).toHaveLength(6) // previous regression
    const sparseAfter = dailyCapsuleWithReserve(sparse, sparseReserve)
    expect(sparseBefore).toHaveLength(15)
    expect(sparseAfter).toHaveLength(15)
    expect(sparseAfter.filter(x => six.some(t => t.ref === x.track.ref))).toHaveLength(6)
    expect(sparseAfter.map(x => x.slot)).toEqual(sparseBefore.map(x => x.slot))
    const allMapped = {...why, ...Object.fromEntries(thirty.map(t => [t.ref, {near:'Favorite', seeds:['seed A','seed B']}]))}
    const mappedSparse = {...sparse, near:baselineCapsuleDiscoveries(thirty, allMapped)}
    expect(dailyCapsuleWithReserve(mappedSparse, capsuleDiscoveries(thirty, six, thirty, allMapped))).toEqual(sparseAfter)
    const partial = {...sparse, stale:stale.slice(0,2), pool:pool.slice(0,1)}
    const partialBefore = dailyCapsule(partial), partialAfter = dailyCapsuleWithReserve(partial, sparseReserve)
    expect(partialAfter).toHaveLength(partialBefore.length)
    expect(partialAfter.filter(x => x.slot === 'stale').length).toBeGreaterThanOrEqual(partialBefore.filter(x => x.slot === 'stale').length)
    expect(partialAfter.filter(x => x.slot === 'random').length).toBeGreaterThanOrEqual(partialBefore.filter(x => x.slot === 'random').length)
  })
})
