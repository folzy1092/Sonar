import { describe, expect, it } from 'vitest'
import { COMPARE_COLUMNS, COMPARE_ROWS } from './compare'

describe('сравнение «Чего нет у других»', () => {
  it('у каждой строки есть значение для каждого сервиса, и только для них', () => {
    for (const row of COMPARE_ROWS) {
      expect(Object.keys(row.has).sort(), row.text).toEqual([...COMPARE_COLUMNS].sort())
      for (const c of COMPARE_COLUMNS) expect(typeof row.has[c], `${row.text} / ${c}`).toBe('boolean')
    }
  })

  it('Sonar умеет всё из списка, строки не повторяются', () => {
    expect(COMPARE_ROWS.length).toBeGreaterThanOrEqual(5)
    expect(COMPARE_ROWS.every((r) => r.has.sonar)).toBe(true)
    expect(new Set(COMPARE_ROWS.map((r) => r.text)).size).toBe(COMPARE_ROWS.length)
  })

  it('Sonar — первый столбец', () => {
    expect(COMPARE_COLUMNS[0]).toBe('sonar')
  })
})
