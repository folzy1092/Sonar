import { describe, expect, it } from 'vitest'
import { COMPARE_COLUMNS, COMPARE_ROWS } from './together'

const TEXTS = COMPARE_ROWS.map((r) => r.text)

describe('таблица «Сервисы те же, плеер один»', () => {
  it('строки не пустые и уникальны', () => {
    expect(TEXTS.length).toBeGreaterThan(0)
    expect(new Set(TEXTS).size).toBe(TEXTS.length)
  })

  it('в каждой строке заполнены все столбцы', () => {
    for (const row of COMPARE_ROWS) {
      expect(Object.keys(row.has).sort(), row.text).toEqual([...COMPARE_COLUMNS].sort())
      for (const c of COMPARE_COLUMNS) expect(typeof row.has[c], `${row.text} / ${c}`).toBe('boolean')
    }
  })

  it('нет длинных тире и точек в конце', () => {
    for (const s of TEXTS) {
      expect(s, s).not.toMatch(/[—–]/)
      expect(s.trim().endsWith('.'), s).toBe(false)
    }
  })

  it('не вся таблица про одно «только у Sonar»: есть строка, где то же есть у части сервисов', () => {
    expect(COMPARE_ROWS.some((r) => r.has.sonar && COMPARE_COLUMNS.some((c) => c !== 'sonar' && r.has[c]))).toBe(true)
  })

  it('у Sonar больше половины галочек по строкам', () => {
    const sonar = COMPARE_ROWS.filter((r) => r.has.sonar).length
    expect(sonar).toBeGreaterThan(COMPARE_ROWS.length / 2)
  })
})
