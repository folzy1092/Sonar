import { describe, expect, it } from 'vitest'
import type { Line } from '../lyrics/core/types'
import { obsFeed, obsSourceSize, rgbToHex, type ObsFeedInput } from './obs-feed'

const line = (time: number, text: string, isBackground = false): Line => ({ time, duration: 2, text, isBackground })

const base: ObsFeedInput = {
  enabled: true,
  currentRef: 'sc:1',
  lyricsRef: 'sc:1',
  synced: true,
  lines: [line(3, 'два'), line(1.2, ' раз '), line(2, '(эхо)', true)],
  offsetSec: 0,
  accent: [255, 136, 0],
}

describe('obsFeed', () => {
  it('отдаёт строки в мс по порядку, без фоновых, с акцентом', () => {
    expect(obsFeed(base)).toEqual({
      track_ref: 'sc:1',
      lines: [
        [1200, 'раз'],
        [3000, 'два'],
      ],
      accent: '#ff8800',
    })
  })

  it('учитывает сдвиг как LyricsView: положительный — строка раньше', () => {
    expect(obsFeed({ ...base, offsetSec: 0.5 }).lines).toEqual([
      [700, 'раз'],
      [2500, 'два'],
    ])
    expect(obsFeed({ ...base, offsetSec: 2 }).lines[0]).toEqual([0, 'раз'])
  })

  it('без строк: выключено, текст без времени или от другого трека', () => {
    expect(obsFeed({ ...base, enabled: false }).lines).toEqual([])
    expect(obsFeed({ ...base, synced: false }).lines).toEqual([])
    expect(obsFeed({ ...base, lyricsRef: 'sc:2' }).lines).toEqual([])
    expect(obsFeed({ ...base, currentRef: null })).toEqual({ track_ref: '', lines: [], accent: '#ff8800' })
  })

  it('акцент — #rrggbb или null', () => {
    expect(rgbToHex([0, 15, 300])).toBe('#000fff')
    expect(rgbToHex(null)).toBeNull()
    expect(rgbToHex([Number.NaN, 0, 0])).toBeNull()
  })
})

describe('obsSourceSize', () => {
  it('совпадает с плашками obs.html', () => {
    expect(obsSourceSize('card', false)).toEqual({ w: 450, h: 130 })
    expect(obsSourceSize('card', true)).toEqual({ w: 450, h: 156 })
    expect(obsSourceSize('island', true)).toEqual({ w: 360, h: 72 })
    expect(obsSourceSize('strip', false)).toEqual({ w: 720, h: 52 })
  })
})
