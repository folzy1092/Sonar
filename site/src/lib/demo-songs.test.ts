import { describe, expect, it } from 'vitest'
import sharp from 'sharp'
import { songs, coverUrl } from './demo-songs'
import { demoTheme } from './demo-theme'

describe('обложки демонстраций', () => {
  it('на каждую запись приходится свой квадратный исходник', async () => {
    expect(new Set(Object.values(songs).map(s => s.cv)).size).toBe(Object.keys(songs).length)
    for (const s of Object.values(songs)) {
      const {width,height} = await sharp('public' + coverUrl(s.cv)).metadata()
      expect(width).toBe(height)
      expect(width).toBeGreaterThanOrEqual(192)
      expect(s.time).toMatch(/^\d+:[0-5]\d$/)
    }
  })
  it('использует токены обеих тем Windows из одной обложки', async () => {
    const [dark,light] = await Promise.all([false,true].map(light => demoTheme(songs.mumble.cv,light)))
    for (const key of ['--bg','--surface-1','--surface-2','--text','--text-2','--accent']) {
      expect(dark[key]).toBeTruthy()
      expect(light[key]).toBeTruthy()
    }
    expect(dark['--bg']).not.toBe(light['--bg'])
  })
})
