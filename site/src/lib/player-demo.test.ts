import { describe, expect, it } from 'vitest'
import { clock, createDemo, tracks } from './player-demo'
describe('silent showcase', () => {
  it('starts paused, advances only after play and stops on pause', () => {
    const d = createDemo(); d.tick(); expect(d.seconds).toBe(0)
    d.toggle(); d.tick(); expect(d.seconds).toBe(1); d.pause(); d.tick(); expect(d.seconds).toBe(1)
  })
  it('wraps manual navigation, resets seek and remembers each like only in this demo', () => {
    const d = createDemo(); d.like(); d.seek(25); d.step(-1)
    expect(d.index).toBe(tracks.length - 1); expect(d.seconds).toBe(0); expect(d.liked).toBe(false)
    d.step(1); expect(d.liked).toBe(true); d.like(); expect(d.liked).toBe(false)
    expect(createDemo().liked).toBe(false)
  })
  it('keeps the Windows and iPhone previews independent', () => {
    const phone = createDemo(), windows = createDemo()
    windows.step(1); windows.like(); windows.toggle(); windows.tick()
    expect(phone.index).toBe(0); expect(phone.liked).toBe(false)
    expect(phone.playing).toBe(false); expect(phone.seconds).toBe(0)
    phone.step(1); expect(phone.liked).toBe(false); expect(windows.liked).toBe(true)
  })
  it('clamps a seek, advances at the end, and stops at the last track', () => {
    const d = createDemo(); d.seek(-5); expect(d.seconds).toBe(0); d.seek(Infinity); expect(d.seconds).toBe(0)
    d.seek(99999); expect(d.seconds).toBe(d.track.duration); d.toggle(); d.tick()
    expect(d.index).toBe(1); expect(d.playing).toBe(true); d.select(2); d.seek(d.track.duration - 1)
    d.tick(); expect(d.playing).toBe(false); expect(d.seconds).toBe(d.track.duration)
    expect(clock(126)).toBe('2:06')
  })
})
