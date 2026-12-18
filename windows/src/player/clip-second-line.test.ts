import { describe, expect, it } from 'vitest'
import { lineSub, secondLine } from './clip-second-line'

describe('вторая строка в режиме клипа', () => {
  it('перевод и транслитерация склеиваются, пустая строка песни их не получает', () => {
    expect(lineSub('Привет', undefined, 'Hello')).toBe('Hello')
    expect(lineSub('Привет', 'Privet', 'Hello')).toBe('Privet · Hello')
    expect(lineSub('Привет', null, null)).toBe('')
    expect(lineSub('', 'x', 'y')).toBe('')
    expect(lineSub(undefined, 'x', 'y')).toBe('')
  })
  it('перевод есть — он вместо следующей строки; нет — следующая строка', () => {
    expect(secondLine(3, 'Hello', 'next line')).toEqual({ text: 'Hello', sub: true })
    expect(secondLine(3, '', 'next line')).toEqual({ text: 'next line', sub: false })
  })
  it('до первой строки перевод не показывается', () => {
    expect(secondLine(-1, 'Hello', 'first')).toEqual({ text: 'first', sub: false })
  })
})
