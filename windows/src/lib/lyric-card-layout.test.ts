import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'
import { LYRIC_TEXT_WIDTH, layoutLyricCard, wrapLyric, type LyricCardFormat, type LyricCardLayout } from './lyric-card-layout'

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
      const { size, plates } = layoutLyricCard(c.lines, c.format, measure)
      for (const row of plates.flat()) expect(measure(row, size)).toBeLessThanOrEqual(LYRIC_TEXT_WIDTH)
    }
  })

  it('CJK без пробелов режется по знакам, ничего не теряя', () => {
    const text = '夜に駆ける君の声が聞こえる今でもずっと忘れないよ'
    const rows = wrapLyric(text, 64, LYRIC_TEXT_WIDTH, measure)
    expect(rows.length).toBeGreaterThan(1)
    expect(rows.join('')).toBe(text)
  })

  it('пустой выбор — пустая карточка без обрезки', () => {
    expect(layoutLyricCard(['', '  '], 'feed', measure)).toEqual({ size: 64, plates: [], truncated: false })
  })
})
