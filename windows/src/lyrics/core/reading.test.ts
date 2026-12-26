import { describe, expect, it } from 'vitest'
import { includesLine, lineMatches, lineRange, selectLine } from './reading'

const lines = ['Ещё раз', 'Café', 'Второй голос', '', 'Ещё раз'].map((text, index) => ({
  text, time: [0, 4, 4, 8, 11][index], duration: 3, isBackground: index === 2,
}))

describe('Чтение', () => {
  it('находит каждый припев, в том числе без синхронизации', () => {
    expect(lineMatches(lines.map(l => ({ ...l, time: 0 })), ' ЕЩЕ   РАЗ ')).toEqual([0, 4])
    expect(lineMatches(lines, 'cafe\u0301')).toEqual([1])
    expect(lineMatches(lines, '  ')).toEqual([])
    expect(lineMatches(lines, '.*')).toEqual([])
  })
  it('ищет и в переводе, но не удваивает строку', () => {
    expect(lineMatches(lines, 'раз', ['раз', 'Раз', null, 'Раз'])).toEqual([0, 1, 4])
  })
})

describe('Фрагмент текста', () => {
  it('работает с обратным порядком, третья строка начинает новое выделение', () => {
    const single = selectLine(null, 2)
    const both = selectLine(single, 0)
    expect(includesLine(both, 1)).toBe(true)
    expect(includesLine(both, 3)).toBe(false)
    expect(selectLine(both, 4)).toEqual({ anchor: 4 })
    expect(lineRange(lines, both, 0.3, 15_000)).toEqual({ startMs: 0, endMs: 7_700 })
  })
  it('учитывает оба голоса, смещение, проигрыш и реальную длительность последней строки', () => {
    expect(lineRange(lines, { anchor: 1 }, -1.5, 15_000)).toEqual({ startMs: 5_500, endMs: 9_500 })
    expect(lineRange(lines, { anchor: 4 }, 0, 12_000)).toEqual({ startMs: 11_000, endMs: 12_000 })
    expect(lineRange(lines, { anchor: 4 }, 0, 30_000)).toEqual({ startMs: 11_000, endMs: 14_000 })
  })
  it('не начинает цикл по пустой строке, за пределами источника или с неверным временем', () => {
    expect(lineRange(lines, null, 0, 12_000)).toBeNull()
    expect(lineRange(lines, { anchor: 3 }, 0, 12_000)).toBeNull()
    expect(lineRange(lines, { anchor: 4 }, 0, 10_000)).toBeNull()
    expect(lineRange(lines, { anchor: 4 }, NaN, 15_000)).toBeNull()
    expect(lineRange(lines, { anchor: 4 }, 0, Infinity)).toBeNull()
  })
})
