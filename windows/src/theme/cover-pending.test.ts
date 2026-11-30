import { describe, expect, it, vi } from 'vitest'
import { colorSources, coverPending, settleCover } from './theme.svelte'

describe('тема успевает за обложкой (PACK_1 §7а)', () => {
  it('новая обложка без цвета — сразу нейтральная, известная — сразу её цвет', () => {
    expect(coverPending(true, 'https://c/new.jpg', () => false)).toBe(true)
    expect(coverPending(true, 'https://c/old.jpg', () => true)).toBe(false)
    expect(coverPending(true, null, () => false)).toBe(false)
    expect(coverPending(false, 'https://c/new.jpg', () => false)).toBe(false)
  })

  it('два трека подряд: тема медленной первой обложки не перетирает вторую', async () => {
    vi.useFakeTimers()
    let req = 0
    const slow = () => new Promise<void>((r) => setTimeout(r, 5000))
    const fast = () => Promise.resolve()
    const first = settleCover('https://c/a.jpg', ++req, () => req, slow)
    const second = settleCover('https://c/b.jpg', ++req, () => req, fast)
    await vi.advanceTimersByTimeAsync(200)
    expect(await second).toBe('ready')
    expect(await first).toBe('stale')
    const alone = settleCover('https://c/c.jpg', ++req, () => req, slow)
    await vi.advanceTimersByTimeAsync(200)
    expect(await alone).toBe('neutral')
    const broken = settleCover('https://c/d.jpg', ++req, () => req, () => Promise.reject(new Error('404')))
    expect(await broken).toBe('ready')
    vi.useRealTimers()
  })
})

describe('цвет — из уже показанной обложки (PACK_1 §7а)', () => {
  it('сначала та же картинка, что на экране, потом — локальный /cover', () => {
    const proxy = 'http://127.0.0.1:1/cover?u=x'
    expect(colorSources('https://i1.sndcdn.com/a-t500x500.jpg', proxy)).toEqual(['https://i1.sndcdn.com/a-t500x500.jpg', proxy])
  })
  it('в офлайне показан сам /cover — один запрос', () => {
    const proxy = 'http://127.0.0.1:1/cover?u=x'
    expect(colorSources(proxy, proxy)).toEqual([proxy])
    expect(colorSources(undefined, proxy)).toEqual([proxy])
  })
})
