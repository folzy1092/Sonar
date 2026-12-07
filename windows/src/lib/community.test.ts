import { describe, expect, it } from 'vitest'
import { hoursLabel, ownFooter, parseListeners, parsePlaylists, share } from './community'

const row = (pos: number, username: string, hours = 1) => ({ pos, user: { username, display_name: username.toUpperCase(), avatar_url: null, deep: pos === 1, nick: null }, hours, plays: 3 })

describe('«Сообщество»: слушатели', () => {
  it('разбор ответа и мусор', () => {
    const l = parseListeners({ period: 'month', scope: 'friends', updated_at: 5, items: [row(1, 'mira', 12.5), { pos: 2, user: {} }, row(3, 'lev')], me: { pos: 7, hours: 0.4, plays: 2 } })!
    expect(l.period).toBe('month')
    expect(l.items.map((r) => r.user.username)).toEqual(['mira', 'lev'])
    expect(l.items[0].user.deep).toBe(true)
    expect(l.me).toEqual({ pos: 7, hours: 0.4, plays: 2 })
    expect(parseListeners(null)).toBeNull()
    expect(parseListeners({ period: 'x', scope: 'y' })?.period).toBe('week')
  })

  it('своя строка внизу — только если меня не видно в таблице', () => {
    const l = parseListeners({ items: [row(1, 'mira'), row(2, 'me')], me: { pos: 2, hours: 1, plays: 3 } })!
    expect(ownFooter(l, 'me', 10)).toBeNull()
    expect(ownFooter(l, 'me', 1)).toEqual({ pos: 2, hours: 1, plays: 3 })
    expect(ownFooter({ ...l, me: null }, 'me', 1)).toBeNull()
  })

  it('полоса — доля от лидера', () => {
    expect(share(5, 10)).toBe(0.5)
    expect(share(12, 10)).toBe(1)
    expect(share(3, 0)).toBe(0)
  })

  it('часы', () => {
    expect(hoursLabel(12.5, 'ru')).toBe('12,5')
    expect(hoursLabel(130.4, 'en')).toBe('130')
    expect(hoursLabel(0.04, 'en')).toBe('< 0.1')
    expect(hoursLabel(0, 'en')).toBe('0')
  })
})

describe('«Сообщество»: популярные плейлисты', () => {
  it('без кода — мимо, обложек не больше четырёх', () => {
    const p = parsePlaylists({ items: [{ code: 'ab12', kind: 'album', title: 'X', owner: { username: 'mira' }, covers: ['a', 'b', 'c', 'd', 'e', 5], opens: 3 }, { title: 'нет кода' }] })
    expect(p).toHaveLength(1)
    expect(p[0].kind).toBe('album')
    expect(p[0].covers).toEqual(['a', 'b', 'c', 'd'])
    expect(p[0].owner?.display_name).toBe('mira')
    expect(parsePlaylists(null)).toEqual([])
  })
})

describe('стиль ника в «Слушателях»', () => {
  it('приходит — разбирается, нет — null', () => {
    const l = parseListeners({ items: [{ pos: 1, user: { username: 'anna', nick: { color: 'pink', nick_effect: 'neon' } }, hours: 1, plays: 1 }, row(2, 'mira')] })!
    expect(l.items[0].user.nick).toMatchObject({ effect: 'neon', font: 'default' })
    expect(l.items[0].user.nick?.color).toMatch(/^#/)
    expect(l.items[1].user.nick).toBeNull()
  })
})
