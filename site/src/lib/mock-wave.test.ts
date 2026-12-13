import { describe, expect, test } from 'vitest'
import { waveLevel } from './mock-wave'

describe('waveLevel', () => {
  test('всегда в пределах 0…1', () => {
    for (let t = 0; t < 12; t += 0.7) {
      for (let row = 0; row < 14; row++) {
        for (let col = 0; col < 40; col++) {
          const v = waveLevel(col, row, 40, 14, t)
          expect(v).toBeGreaterThanOrEqual(0)
          expect(v).toBeLessThanOrEqual(1)
        }
      }
    }
  })

  test('на краях сетки точки гаснут, в середине лента есть', () => {
    const column = (col: number, t: number) => Math.max(...Array.from({ length: 14 }, (_, row) => waveLevel(col, row, 40, 14, t)))
    expect(column(0, 2)).toBeLessThan(0.01)
    expect(column(39, 2)).toBeLessThan(0.01)
    expect(column(20, 2)).toBeGreaterThan(0.6)
  })

  test('со временем меняется, при одном времени — одно и то же', () => {
    expect(waveLevel(12, 6, 40, 14, 1)).toBe(waveLevel(12, 6, 40, 14, 1))
    expect(waveLevel(12, 6, 40, 14, 1)).not.toBe(waveLevel(12, 6, 40, 14, 3))
  })

  test('пустая сетка — ноль', () => {
    expect(waveLevel(0, 0, 1, 1, 0)).toBe(0)
  })
})
