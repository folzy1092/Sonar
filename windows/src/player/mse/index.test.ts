import { describe, expect, it } from 'vitest'
import { SeekIndex } from './index'

describe('SeekIndex', () => {
  it('без точек: близко — начало, далеко — по битрейту', () => {
    const idx = new SeekIndex({ time: 0, offset: 100 }, { time: 200, offset: 100 + 200 * 1000 })
    expect(idx.locate(5)).toEqual({ time: 0, offset: 100, known: true })
    expect(idx.locate(50)).toEqual({ time: 50, offset: 100 + 50 * 1000, known: false })
    expect(idx.locate(500).offset).toBe(100 + 200 * 1000)
  })

  it('без конца файла — с последней точки', () => {
    const idx = new SeekIndex({ time: 0, offset: 0 })
    idx.add(30, 3000)
    expect(idx.locate(100)).toEqual({ time: 30, offset: 3000, known: true })
  })

  it('точки сортируются и прореживаются', () => {
    const idx = new SeekIndex({ time: 0, offset: 0 }, { time: 100, offset: 10_000 })
    idx.add(40, 4100)
    idx.add(20, 1900)
    idx.add(20.5, 1950)
    idx.add(-1, 5)
    expect(idx.size).toBe(2)
    expect(idx.locate(25)).toEqual({ time: 20, offset: 1900, known: true })
    expect(idx.locate(35).offset).toBe(1900 + Math.floor(0.75 * 2200))
  })
})
