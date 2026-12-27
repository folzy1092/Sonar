import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'
import { LYRIC_TEXT_WIDTH, layoutLyricCard, wrapLyric, type LyricCardFormat, type LyricCardLayout } from './lyric-card-layout'

it('сохраняет составные знаки при переносе длинного слова и смешанном письме', () => {
  const symbol = 'a\u0308'
  const rows = wrapLyric(symbol.repeat(6), 10, 3, text => text.length)
  expect(rows).toEqual(Array(6).fill(symbol))
  const mixed = '123 العربية 測試'.repeat(6)
  const lines = wrapLyric(mixed, 10, 7, text => text.length)
  expect(lines.join('').replace(/\s/g, '')).toBe(mixed.replace(/\s/g, ''))
  expect(lines.every(row => row.length <= 7)).toBe(true)
})

interface Fixture {
  measure: { cjk: number; space: number; other: number }
  cases: { name: string; format: LyricCardFormat; lines: string[]; expect: LyricCardLayout }[]
}

const fixture: Fixture = JSON.parse(
  readFileSync(new URL('../../../site/src/lib/lyric-card.fixture.json', import.meta.url), 'utf8'),
)

const isCjk = (c: number) => (c >= 0x3000 && c <= 0x9fff) || (c >= 0xac00 && c <= 0xd7af) || (c >= 0xff00 && c <= 0xffef)

/** Условная ширина из примера — та же на iPhone (LyricCardLayoutTests.swift). */
function measure(text: string, size: number): number {
  const m = fixture.measure
  return Array.from(text).reduce((w, ch) => w + (ch === ' ' ? m.space : isCjk(ch.codePointAt(0)!) ? m.cjk : m.other) * size, 0)
}

describe('карточка строк — раскладка', () => {
  it.each(fixture.cases)('$name совпадает с общим примером', (c) => {
    expect(layoutLyricCard(c.lines, c.format, measure)).toEqual(c.expect)
  })

  it('каждая строка влезает в ширину', () => {
    for (const c of fixture.cases) {
      const { size, verses } = layoutLyricCard(c.lines, c.format, measure)
      for (const row of verses.flat()) expect(measure(row, size)).toBeLessThanOrEqual(LYRIC_TEXT_WIDTH)
    }
  })

  it('CJK без пробелов режется по знакам, ничего не теряя', () => {
    const text = '夜に駆ける君の声が聞こえる今でもずっと忘れないよ'
    const rows = wrapLyric(text, 64, LYRIC_TEXT_WIDTH, measure)
    expect(rows.length).toBeGreaterThan(1)
    expect(rows.join('')).toBe(text)
  })

  it('предлог в 1–2 буквы не остаётся в конце строки', () => {
    const rows = wrapLyric('Он шёл по мосту и я шёл за ним в тот день когда всё было иначе', 76, LYRIC_TEXT_WIDTH, measure)
    for (const row of rows.slice(0, -1)) expect(row).not.toMatch(/(^|\s)\p{L}{1,2}$/u)
  })

  it('цепочка коротких слов не рвёт слова', () => {
    const text = 'So I go to my love and it is so on we go up in my head now'
    const rows = wrapLyric(text, 76, LYRIC_TEXT_WIDTH, measure)
    expect(rows.join(' ')).toBe(text)
  })

  it('последняя строка не короче трети первой', () => {
    const rows = wrapLyric('Тишина над городом висит как тяжёлое облако без края', 76, LYRIC_TEXT_WIDTH, measure)
    expect(rows.length).toBeGreaterThan(1)
    expect(measure(rows[rows.length - 1], 76)).toBeGreaterThan(measure(rows[0], 76) / 3)
  })

  it('пустой выбор — пустая карточка без обрезки', () => {
    expect(layoutLyricCard(['', '  '], 'feed', measure)).toEqual({ size: 76, verses: [], truncated: false })
  })
})
