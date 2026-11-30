// Те же примеры — в ios/SonarTests/TasteShadesTests.swift (правила общие).
import { describe, expect, it } from 'vitest'
import {
  graphKey,
  groupArtists,
  hideHint,
  HINT_HIDE_MS,
  mapEdges,
  releaseArtistKeys,
  shadeCovers,
  shadeLevel,
  tasteHints,
  tasteShades,
  withShadeLevel,
  type TasteArtist,
} from './taste-shades'

const art = (key: string, plays: number, extra: Partial<TasteArtist> = {}): TasteArtist => ({
  key,
  name: key.toUpperCase(),
  plays,
  recent: 0,
  liked: 0,
  skips: 0,
  covers: [`c-${key}`],
  ...extra,
})

describe('оттенки: группировка по связям', () => {
  it('связанные — один оттенок, без связей — свой', () => {
    const a = [art('a', 50), art('b', 30), art('c', 10), art('d', 5)]
    const g = groupArtists(a, [
      { a: 'a', b: 'b', w: 1 },
      { a: 'b', b: 'c', w: 1 },
    ])
    expect(g).toEqual([['a', 'b', 'c'], ['d']])
  })

  it('две плотные кучки через слабый мост не сливаются', () => {
    const a = [art('a1', 40), art('a2', 30), art('a3', 20), art('b1', 35), art('b2', 25), art('b3', 15)]
    const e = [
      { a: 'a1', b: 'a2', w: 3 },
      { a: 'a2', b: 'a3', w: 3 },
      { a: 'a1', b: 'a3', w: 3 },
      { a: 'b1', b: 'b2', w: 3 },
      { a: 'b2', b: 'b3', w: 3 },
      { a: 'b1', b: 'b3', w: 3 },
      { a: 'a3', b: 'b3', w: 0.5 },
    ]
    const g = groupArtists(a, e).map((x) => [...x].sort())
    expect(g).toHaveLength(2)
    expect(g).toContainEqual(['a1', 'a2', 'a3'])
    expect(g).toContainEqual(['b1', 'b2', 'b3'])
  })

  it('ключи карты: буквы и цифры в нижнем регистре', () => {
    expect(graphKey('Lil Peep')).toBe('lilpeep')
    expect(graphKey('ЛСП')).toBe('лсп')
    expect(graphKey(' $$$ ')).toBe('$$$')
    const edges = mapEdges([art('lil peep', 1, { name: 'Lil Peep' }), art('xxx', 1, { name: 'XXX' })], [{ a: 'lilpeep', b: 'xxx', w: 2 }, { a: 'lilpeep', b: 'nobody', w: 1 }])
    expect(edges).toEqual([{ a: 'lil peep', b: 'xxx', w: 2 }])
  })
})

describe('оттенки: доли, хвост, порядок, имена', () => {
  it('доли целыми процентами, < 1 % — в «Остальное», сверху самый большой', () => {
    const a = [art('a', 60), art('b', 39), art('tiny', 1, { liked: 0 }), art('liked-only', 0, { liked: 2 })]
    const edges = [{ a: 'a', b: 'liked-only', w: 1 }]
    const v = tasteShades(a, edges, {})
    expect(v.total).toBe(100)
    expect(v.shades.map((s) => [s.id, s.share])).toEqual([
      ['shade:a', 60],
      ['shade:b', 39],
      ['shade:tiny', 1],
    ])
    // 1 из 100 — ровно 1 %, остаётся; хвост — меньше 1 %
    const v2 = tasteShades([art('a', 300), art('b', 199), art('tiny', 1)], [], {})
    expect(v2.rest).toEqual({ share: 0, count: 1 })
    expect(v.shades[0].keys).toEqual(['a', 'liked-only'])
  })

  it('не больше 12 оттенков, лишнее — в хвост', () => {
    const a = Array.from({ length: 15 }, (_, i) => art(`x${String(i).padStart(2, '0')}`, 100 - i))
    const v = tasteShades(a, [], {})
    expect(v.shades).toHaveLength(12)
    expect(v.rest?.count).toBe(3)
  })

  it('имена: до трёх — все, больше — два и «и ещё N»', () => {
    const three = tasteShades([art('a', 3), art('b', 2), art('c', 1)], [{ a: 'a', b: 'b', w: 1 }, { a: 'b', b: 'c', w: 1 }], {})
    expect(three.shades[0].names).toEqual(['A', 'B', 'C'])
    expect(three.shades[0].more).toBe(0)
    const five = tasteShades(
      ['a', 'b', 'c', 'd', 'e'].map((k, i) => art(k, 10 - i)),
      ['b', 'c', 'd', 'e'].map((k) => ({ a: 'a', b: k, w: 1 })),
      {},
    )
    expect(five.shades[0].names).toEqual(['A', 'B'])
    expect(five.shades[0].more).toBe(3)
  })

  it('пусто — без оттенков', () => {
    expect(tasteShades([], [], {})).toEqual({ shades: [], rest: null, total: 0 })
  })

  it('коллаж без повторов, до 4', () => {
    expect(shadeCovers([art('a', 1, { covers: ['1', '2'] }), art('b', 1, { covers: ['1', '3', '4'] }), art('c', 1, { covers: ['5'] })])).toEqual([
      '1',
      '5',
      '2',
      '3',
    ])
  })
})

describe('оттенки: уровень', () => {
  it('большинство — выбрано, поровну — ничего', () => {
    expect(shadeLevel(['a', 'b', 'c'], { a: { name: 'A', level: 'less' }, b: { name: 'B', level: 'less' } })).toBe('less')
    expect(shadeLevel(['a', 'b'], { a: { name: 'A', level: 'less' } })).toBeNull()
    expect(shadeLevel(['a', 'b', 'c'], {})).toBe('mid')
  })

  it('уровень оттенка пишется каждому артисту, «Средне» — снимает', () => {
    const p = withShadeLevel({}, [{ name: 'A' }, { name: 'B' }], 'never')
    expect(p).toEqual({ a: { name: 'A', level: 'never' }, b: { name: 'B', level: 'never' } })
    expect(withShadeLevel(p, [{ name: 'A' }, { name: 'B' }], 'mid')).toEqual({})
  })
})

describe('подсказки «Может, чаще?»', () => {
  const now = 1_000 * HINT_HIDE_MS
  it('слушаешь без уровня, окружение, частые пропуски — по одной каждого вида, до трёх', () => {
    const a = [art('fresh', 5, { recent: 4 }), art('fresh2', 4, { recent: 3 }), art('skipped', 2, { skips: 4 })]
    const hints = tasteHints(a, {}, [{ name: 'Neighbour', from: 'A' }], {}, now)
    expect(hints.map((h) => [h.kind, h.key, h.level])).toEqual([
      ['listening', 'fresh', 'more'],
      ['around', 'neighbour', 'more'],
      ['skips', 'skipped', 'less'],
    ])
  })

  it('с уровнем и скрытые крестиком — не показываем; через 30 дней — снова', () => {
    const a = [art('fresh', 5, { recent: 4 })]
    expect(tasteHints(a, { fresh: { name: 'FRESH', level: 'more' } }, [], {}, now)).toEqual([])
    const hidden = hideHint({}, 'listening:fresh', now)
    expect(tasteHints(a, {}, [], hidden, now + 1000)).toEqual([])
    expect(tasteHints(a, {}, [], hidden, now + HINT_HIDE_MS)).toHaveLength(1)
  })

  it('старые отметки крестика выкидываются', () => {
    expect(hideHint({ old: 0 }, 'x', now)).toEqual({ x: now })
  })
})

describe('новинки: чьи', () => {
  it('подписки, оттенки ≥ 2 % и «Чаще»; «Реже» и «Никогда» — никогда', () => {
    const v = tasteShades([art('big', 98), art('lonely', 1), art('one', 1)], [], {})
    const keys = releaseArtistKeys(v, { one: { name: 'One', level: 'more' }, big: { name: 'Big', level: 'less' } }, ['Follow Me'])
    expect([...keys].sort()).toEqual(['follow me', 'one'])
  })
})
