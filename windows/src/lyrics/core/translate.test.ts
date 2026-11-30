import { describe, expect, it } from 'vitest'
import { compact, expand, hasTranslit } from './translate'

const TEXT = ['[Припев]', '', '東京の夜', '   ', 'Hello', '']

describe('перевод с сервера: склейка со строками текста', () => {
  it('пустые строки не уходят, номера помнятся', () => {
    expect(compact(TEXT)).toEqual({ sent: ['[Припев]', '東京の夜', 'Hello'], at: [0, 2, 4] })
  })
  it('ответ встаёт на свои строки, паузы и заголовок — пустые', () => {
    const { at } = compact(TEXT)
    const r = expand(
      { same: false, lines: [{ tr: '', translit: null }, { tr: 'Ночь в Токио', translit: 'tokyo no yoru' }, { tr: 'Привет', translit: '' }] },
      at,
      TEXT.length,
    )
    expect(r).toEqual({ tr: ['', '', 'Ночь в Токио', '', 'Привет', ''], translit: [null, null, 'tokyo no yoru', null, null, null] })
    expect(hasTranslit(r)).toBe(true)
  })
  it('ответ не той длины — не наш текст', () => {
    expect(expand({ same: false, lines: [{ tr: 'x', translit: null }] }, [0, 2], 3)).toBeNull()
    expect(hasTranslit(null)).toBe(false)
  })
})
