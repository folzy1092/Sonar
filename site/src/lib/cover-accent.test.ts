import { describe, expect, test } from 'vitest'
import { accentCss, pickAccent } from './cover-accent'

function fill(colors: [number, number, number, number][]): number[] {
  return colors.flatMap(([r, g, b, n]) => Array.from({ length: n }, () => [r, g, b, 255]).flat())
}

describe('акцент профиля из обложки', () => {
  test('серая обложка — без акцента', () => {
    expect(
      pickAccent(
        fill([
          [20, 20, 20, 300],
          [200, 200, 200, 300],
          [128, 128, 128, 200],
        ]),
      ),
    ).toBeNull()
  })
  test('цветное пятно берётся, даже если его меньше фона', () => {
    const c = pickAccent(
      fill([
        [15, 15, 15, 700],
        [220, 40, 40, 300],
      ]),
    )
    expect(c).not.toBeNull()
    expect(c![0]).toBeGreaterThan(c![1])
  })
  test('акцент на тёмном фоне всегда светлый', () => {
    expect(accentCss([60, 0, 0])).toMatch(/ 62%\)$/)
    expect(accentCss([255, 250, 250])).toMatch(/ 80%\)$/)
  })
  test('прозрачные пиксели не считаются', () => {
    expect(pickAccent([255, 0, 0, 0, 255, 0, 0, 0])).toBeNull()
  })
})
