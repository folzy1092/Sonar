import { describe, expect, it } from 'vitest'
import { miniScale, miniTall } from './mini-fit'

describe('miniScale', () => {
  it('стандартный и меньший размер — без увеличения', () => {
    expect(miniScale(340, 64)).toBe(1)
    expect(miniScale(200, 30)).toBe(1)
  })
  it('растёт по меньшей стороне', () => {
    expect(miniScale(680, 128)).toBe(2)
    expect(miniScale(900, 128)).toBe(2)
    expect(miniScale(340, 300)).toBe(1)
  })
  it('мусор — 1', () => {
    expect(miniScale(NaN, 100)).toBe(1)
  })
})

describe('miniTall', () => {
  it('две строки названия — когда внутренняя высота от 90', () => {
    expect(miniTall(64, 1)).toBe(false)
    expect(miniTall(120, 1)).toBe(true)
    expect(miniTall(128, 2)).toBe(false)
  })
})
