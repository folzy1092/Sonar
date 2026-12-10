import { describe, expect, it } from 'vitest'
import { FAQ } from '../content/faq'
import { plainText } from './faq'
import { MAX_SUGGESTIONS, stems, suggestFaq, type FaqEntry } from './faq-suggest'

const REAL: FaqEntry[] = FAQ.flatMap((g) => g.items.map((i) => ({ id: i.id, q: i.q, body: i.a.map(plainText).join(' ') })))
const ids = (text: string) => suggestFaq(text, REAL).map((e) => e.id)

const entry = (id: string, q: string, body = ''): FaqEntry => ({ id, q, body })

describe('основы слов', () => {
  it('короткие и служебные слова отбрасываются, окончания обрезаются', () => {
    expect(stems('Привет, у меня не работает оплата!')).toEqual(['оплат'])
    expect(stems('оплатил оплата оплатить')).toEqual(['оплат'])
    expect(stems('Пароль, пароля')).toEqual(['парол'])
  })

  it('ё и регистр не мешают', () => {
    expect(stems('Платёж ПЛАТЕЖ')).toEqual(['плате'])
  })

  it('пустое и знаки — ничего', () => {
    expect(stems('')).toEqual([])
    expect(stems('?! ... —')).toEqual([])
  })
})

describe('подбор вопросов', () => {
  it('находит вопрос по слову из заголовка', () => {
    expect(ids('Антивирус ругается на установщик')[0]).toBe('smartscreen')
    expect(ids('не могу поставить на iPhone')).toContain('ios')
    expect(ids('как поставить на Android')).toContain('android')
    expect(ids('как удалить аккаунт')[0]).toBe('delete')
  })

  it('слово в другой форме всё равно находит', () => {
    expect(ids('Не нахожу текста песни')).toContain('lyrics')
  })

  it('слово только в ответе весит меньше и одно не проходит', () => {
    const list = [entry('a', 'Про звук', 'Здесь рассказано про эквалайзер и реверберацию')]
    expect(suggestFaq('эквалайзер', list)).toEqual([])
    expect(suggestFaq('эквалайзер реверберация эффекты', [entry('a', 'Про звук', 'эквалайзер реверберация эффекты')])).toHaveLength(1)
  })

  it('не больше трёх, лучшие первыми', () => {
    const list = [
      entry('1', 'Плейлист из файла'),
      entry('2', 'Плейлист и лайки'),
      entry('3', 'Как перенести плейлист и лайки'),
      entry('4', 'Ещё один плейлист'),
      entry('5', 'Совсем другое'),
    ]
    const got = suggestFaq('перенести плейлист и лайки', list)
    expect(got.length).toBe(MAX_SUGGESTIONS)
    expect(got[0].id).toBe('3')
  })

  it('при равных очках — в порядке списка', () => {
    const list = [entry('b', 'Плейлист раз'), entry('a', 'Плейлист два')]
    expect(suggestFaq('плейлист', list).map((e) => e.id)).toEqual(['b', 'a'])
  })

  it('пустой, короткий и общий текст — тишина', () => {
    expect(ids('')).toEqual([])
    expect(ids('   ')).toEqual([])
    expect(ids('да')).toEqual([])
    expect(ids('Привет, помогите пожалуйста, спасибо')).toEqual([])
  })

  it('limit подрезает и не уходит в минус', () => {
    expect(suggestFaq('плейлист', [entry('a', 'Плейлист')], 0)).toEqual([])
    expect(suggestFaq('плейлист', [entry('a', 'Плейлист')], -2)).toEqual([])
  })
})
