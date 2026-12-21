import { describe, expect, it, vi } from 'vitest'
import {
  coverPalette, COVER_STRENGTHS, keepsContrast, pickAccent, pickBase, readable, SURFACES, themeFrom, TINTS,
  type RGB, type Surface,
} from './palette'
import { colorSources, theme } from './theme.svelte'

const pixels = (rgb: RGB, n: number, alpha = 255) => Array.from({ length: n }, () => [...rgb, alpha]).flat()
const gray: RGB = [36, 36, 36]
const yellow: RGB = [246, 210, 12]
// Синтетика 64×64. Отдельно проверяем долю цветных пикселей (3,37%) и долю всего кластера (7,03%).
const letters = [...pixels(gray, 3958), ...pixels(yellow, 138)]
const olive = [...pixels(gray, 3808), ...pixels([154, 146, 105], 288)]

describe('площадь цвета на обложке', () => {
  it('не выбирает надпись или логотип на сером фоне, даже с шумом в тенях', () => {
    const gradient = Array.from({ length: 256 }, (_, v) => [v, v, v, 255]).flat()
    for (const px of [
      letters, olive, gradient, pixels([0, 0, 0], 50), pixels([242, 241, 244], 50),
      [...pixels([2, 1, 11], 300), ...pixels(gray, 200), ...pixels([255, 10, 20], 40)],
      [...pixels(gray, 92), ...pixels([248, 10, 138], 8), ...pixels(yellow, 900, 0)],
    ]) {
      expect(pickAccent(px)).toBeNull()
      expect(pickBase(px)).toBeNull()
      expect(coverPalette(px)).toMatchObject({ lightness: expect.any(Number) })
    }
    expect(coverPalette(pixels(yellow, 50, 0))).toBeNull()
    expect(coverPalette(pixels([0, 0, 0], 50))?.lightness).toBe(0)
  })

  it('сохраняет цветное поле и второй акцент, не считает прозрачные пиксели', () => {
    const blue: RGB = [70, 80, 110]
    const red: RGB = [240, 30, 40]
    const duo = coverPalette([...pixels(blue, 920), ...pixels(red, 80)])
    expect(duo).toMatchObject({ base: blue, accent: red })
    const gold = coverPalette([...pixels(gray, 20), ...pixels(yellow, 80), ...pixels(gray, 1500, 0)])
    expect(gold).toMatchObject({ base: yellow, accent: yellow })
  })

  it('нейтральные панели, акцент, шкалы и состояния сохраняют контраст', () => {
    const { accent, base, lightness } = coverPalette(olive)!
    for (const surface of Object.keys(SURFACES) as Surface[]) {
      for (const light of [false, true]) {
        const plain = themeFrom(null, surface, light)
        for (const tint of TINTS) {
          for (const strength of COVER_STRENGTHS) {
            const t = themeFrom(accent, surface, light, { strength, lightness }, { tint, tone: base })
            expect(t.mono).toBe(true)
            expect(keepsContrast(t, plain)).toBe(true)
            if (readable(plain)) expect(readable(t)).toBe(true)
            // --accent-word относится только к заголовку Главной и имеет свой бежевый цвет.
            for (const [name, value] of Object.entries(t.vars)) {
              if (name !== '--accent-word' && value.startsWith('oklch(')) expect(Number(value.split(' ')[1]), name).toBe(0)
            }
          }
        }
      }
    }
  })
})

it('после таймаута старый цвет не возвращается, ошибка загрузки не отравляет кэш', async () => {
  vi.useFakeTimers()
  const requests: HTMLImageElement[] = []
  const vars = new Map<string, string>()
  const classes = new Set<string>()
  let data = pixels(yellow, 5)
  vi.stubGlobal('Image', class {
    set src(_: string) { requests.push(this as unknown as HTMLImageElement) }
  })
  vi.stubGlobal('document', {
    documentElement: {
      classList: {
        toggle: (name: string, on: boolean) => on ? classes.add(name) : classes.delete(name),
        contains: (name: string) => classes.has(name),
      }, dataset: {},
      style: { setProperty: (k: string, v: string) => vars.set(k, v), removeProperty: (k: string) => vars.delete(k) },
    },
    createElement: () => ({ getContext: () => ({ drawImage() {}, getImageData: () => ({ data }) }) }),
  })
  const load = (url: string | null, cover = true) => theme['apply']({
    cover, url, preset: 'mint', surface: 'classic', light: false, glass: 0.5, strength: 'medium', tint: 'duo',
  })
  try {
    expect(colorSources(undefined, undefined)).toEqual([])
    const slow = load('slow')
    await vi.advanceTimersByTimeAsync(181)
    expect(requests).toHaveLength(1)
    expect(classes.has('neutral-cover')).toBe(true)
    const fallback = vars.get('--bg')
    const next = load('replacement')
    requests[0].onload!(new Event('load'))
    await slow
    expect(vars.get('--bg')).toBe(fallback)
    requests[1].onerror!(new Event('error'))
    await next
    expect(classes.has('neutral-cover')).toBe(false)
    const retry = load('replacement')
    data = olive
    requests[2].onload!(new Event('load'))
    await retry
    expect(vars.get('--bg')).toMatch(/0\.000 0 \/ 0\.5\)/)
    expect(vars.get('--bg')).not.toBe(fallback)
    expect(theme.accent).toBeNull()
    expect(classes.has('neutral-cover')).toBe(true)
    await load('slow')
    expect(theme.accent).toEqual(yellow)
    expect(classes.has('neutral-cover')).toBe(false)
    await load('replacement')
    expect(classes.has('neutral-cover')).toBe(true)
    await load('replacement', false)
    expect(classes.has('neutral-cover')).toBe(false)
    expect(vars.get('--accent')).toBe(themeFrom([62, 207, 142], 'classic').vars['--accent'])
    await load('replacement')
    await load(null)
    expect(classes.has('neutral-cover')).toBe(false)
  } finally {
    vi.unstubAllGlobals()
    vi.useRealTimers()
  }
})
