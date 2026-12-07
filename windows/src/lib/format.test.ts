import { describe, expect, it } from 'vitest'
import { compact, dateLong, durationLong, durationText, localDay, plural, tracksText } from './format'

describe('format', () => {
  it('склоняет', () => {
    expect(tracksText(1)).toBe('1 трек')
    expect(tracksText(3)).toBe('3 трека')
    expect(tracksText(11)).toBe('11 треков')
    expect(tracksText(217)).toBe('217 треков')
    expect(tracksText(22)).toBe('22 трека')
    expect(plural(0, ['a', 'b', 'c'])).toBe('c')
  })
  it('длительность', () => {
    expect(durationText(51 * 60_000)).toBe('51 мин')
    expect(durationText((6 * 60 + 51) * 60_000)).toBe('6 часов 51 мин')
    expect(durationText(2 * 3_600_000)).toBe('2 часа')
  })
  it('коротко числа', () => {
    expect(compact(337, 'en')).toBe('337')
    expect(compact(9400, 'en')).toBe('9.4K')
    expect(compact(109_300, 'en')).toBe('109.3K')
    expect(compact(1_600_000, 'en')).toBe('1.6M')
    // язык Sonar, а не регион: «109,3 тыс.», до одной цифры после запятой (IOS_COMPACT §4)
    const plain = (s: string) => s.replace(/\u00a0/g, ' ') // между числом и «тыс.» — неразрывный пробел
    expect(plain(compact(109_300, 'ru'))).toBe('109,3 тыс.')
    expect(plain(compact(71_640, 'ru'))).toBe('71,6 тыс.')
    expect(plain(compact(1_234_000, 'uk'))).toBe('1,2 млн')
  })

  it('альбом: длительность и дата', () => {
    expect(durationLong(1_244_000)).toBe('20 мин 44 сек')
    expect(durationLong(3_780_000)).toBe('1 час 3 мин')
    expect(dateLong('2025-06-20')).toBe('20 июня 2025')
    // срок подписки приходил полным ISO и выводился как есть (2026-12-07)
    expect(dateLong('2027-01-05T17:46:21.701Z')).toBe('5 января 2027')
    expect(localDay(new Date(2027, 0, 5, 23, 59).getTime())).toBe('2027-01-05')
  })
})
