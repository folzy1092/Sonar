import { describe, expect, it, vi } from 'vitest'
import {
  contrast, coverPalette, COVER_STRENGTHS, keepsContrast, pickAccent, pickBase, readable, rgbToOklch, SURFACES, themeFrom, TINTS,
  type RGB, type Surface,
} from './palette'
import { colorOf, colorSources, theme } from './theme.svelte'

const pixels = (rgb: RGB, n: number, alpha = 255) => Array.from({ length: n }, () => [...rgb, alpha]).flat()
const gray: RGB = [36, 36, 36]
const yellow: RGB = [246, 210, 12]
// Синтетика 64×64. Отдельно проверяем долю цветных пикселей (3,37%) и долю всего кластера (7,03%).
const letters = [...pixels(gray, 3958), ...pixels(yellow, 138)]
const olive = [...pixels(gray, 3808), ...pixels([154, 146, 105], 288)]
const pale: RGB = [251, 249, 246]
const ink: RGB = [17, 15, 14]
const skin: RGB = [199, 144, 117]
const portrait = [...pixels(pale, 530), ...pixels(ink, 170), ...pixels(skin, 300)]
// Синтетические поля по пропорциям скриншота: почти черные тени, темно-синий фон,
// холодные светлые полутона и небольшой красный акцент. Исходная картинка не хранится.
const coldPortrait = [
  ...pixels([9, 10, 12], 33), ...pixels([14, 26, 38], 18), ...pixels([24, 45, 63], 12),
  ...pixels([48, 67, 86], 4), ...pixels([91, 126, 150], 19), ...pixels([140, 176, 200], 12),
  ...pixels([157, 36, 49], 2),
]

// Пропорции цветовых групп в 64×64 пробе смешанной обложки, без изображения и геометрии.
const mixedCover = [
  ...pixels([238, 238, 244], 338), ...pixels([62, 58, 61], 96), ...pixels([9, 5, 6], 22),
  ...pixels([138, 129, 140], 150), ...pixels([114, 83, 90], 125), ...pixels([99, 117, 140], 73),
  ...pixels([133, 60, 45], 96), ...pixels([66, 122, 158], 100),
]

const mutedFrameCover = [
  ...pixels([2, 1, 2], 387), ...pixels([203, 184, 167], 219),
  ...pixels([174, 151, 132], 174), ...pixels([72, 20, 23], 120),
  ...pixels([133, 113, 98], 100),
]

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
      expect(coverPalette(px)).toMatchObject({ lightness: expect.any(Number), automaticNeutral: true })
    }
    expect(coverPalette(pixels(yellow, 50, 0))).toBeNull()
    expect(coverPalette(pixels([0, 0, 0], 50))?.lightness).toBe(0)
  })

  it('сохраняет цветное поле и второй акцент, не считает прозрачные пиксели', () => {
    const blue: RGB = [70, 80, 110]
    const red: RGB = [240, 30, 40]
    const duo = coverPalette([...pixels(blue, 920), ...pixels(red, 80)])
    expect(duo).toMatchObject({ base: blue, accent: red, automaticNeutral: false })
    const gold = coverPalette([...pixels(gray, 20), ...pixels(yellow, 80), ...pixels(gray, 1500, 0)])
    expect(gold).toMatchObject({ base: yellow, accent: yellow })
  })

  it('не теряет медиану цветности, когда на стартовых точках кластеров лежат серые полосы', () => {
    // Поля одинаковой площади, разделители серые. В среднем RGB тоже серый,
    // но у 58 из 64 столбцов цветность выше порога.
    const warm: RGB = [72, 20, 23]
    const cold: RGB = [20, 72, 69]
    const stripe: RGB = [46, 46, 46]
    const rows = Array.from({ length: 64 * 64 }, (_, i) => {
      const x = i % 64
      const edge = x === 0 || x === 63 || x % 13 === 12
      return [...(edge ? stripe : i < 2048 ? warm : cold), 255]
    })
    for (const order of [rows, [...rows].reverse()]) {
      const info = coverPalette(new Uint8ClampedArray(order.flat()))!
      expect(info.automaticNeutral).toBe(false)
      expect([warm, cold]).toContainEqual(info.accent)
      for (const light of [true, false]) {
        const result = themeFrom(info.accent, 'classic', light, {
          lightness: info.lightness, strength: 'strong', confirmedColor: true,
        })
        expect(result.lch.bg.c).toBeGreaterThan(0)
        expect(contrast(result.accent, result.ink)).toBeGreaterThanOrEqual(4.5)
        expect(keepsContrast(result, themeFrom(null, 'classic', light))).toBe(true)
      }
    }
  })

  it('не передаёт в CSS испорченные компоненты цвета', () => {
    const good: RGB = [42, 60, 91]
    for (const invalid of [[NaN, 20, 23], [20, 256, 24], [8, -1, 240], [2, Infinity, 5]] as RGB[]) {
      expect(themeFrom(invalid).vars).toEqual(themeFrom(null).vars)
      expect(themeFrom(good, 'classic', false, null, { tint: 'duo', tone: invalid }).vars)
        .toEqual(themeFrom(good, 'classic', false).vars)
    }
  })

  it('нижняя медиана покрытия гасит фон светлого портрета, не стирая локальную палитру картинки', () => {
    const softWarm: RGB = [180, 161, 149]
    const letterbox = [...pixels(pale, 500), ...pixels(skin, 500), ...pixels(yellow, 400, 0)]
    const nearWhite = [...pixels(pale, 500), ...pixels(ink, 500)]
    for (const px of [portrait, letterbox, nearWhite, pixels(softWarm, 100)]) {
      expect(coverPalette(px)?.automaticNeutral).toBe(true)
      // Порядок обхода пикселей не должен менять классификацию.
      const reverse = new Uint8ClampedArray(Array.from({ length: px.length / 4 }, (_, n) =>
        px.slice(px.length - 4 * (n + 1), px.length - 4 * n)).flat())
      expect(coverPalette(reverse)?.automaticNeutral).toBe(true)
    }
    const result = coverPalette(portrait)!
    expect(result.accent).toEqual(skin)
    const expectedL = [pale, ink, skin].reduce((l, c, i) => l + rgbToOklch(c).l * [0.53, 0.17, 0.30][i], 0)
    expect(result.lightness).toBeCloseTo(expectedL, 10)
  })

  it('не обесцвечивает коричневое и оливковое цветовые поля или разные насыщенные оттенки', () => {
    const brown: RGB = [131, 72, 39]
    const intentionallyOlive: RGB = [121, 113, 56]
    const cyan: RGB = [20, 200, 190]
    const red: RGB = [239, 35, 44]
    for (const color of [brown, intentionallyOlive]) {
      const px = [...pixels(color, 720), ...pixels(pale, 280)]
      expect(coverPalette(px)).toMatchObject({ automaticNeutral: false, base: color })
    }
    expect(coverPalette([...pixels(cyan, 400), ...pixels(red, 390), ...pixels(ink, 210)])?.automaticNeutral).toBe(false)
    expect(coverPalette([...pixels(brown, 501), ...pixels(pale, 499)])?.automaticNeutral).toBe(false)
  })

  it('сохраняет оттенки двух крупных цветных областей на нейтральной бумаге', () => {
    expect(coverPalette(mixedCover)?.automaticNeutral).toBe(false)
    // Два соседних оттенка кожи — один объект, а маленький контрастный логотип — не второе поле.
    for (const px of [
      [...pixels(pale, 600), ...pixels(skin, 200), ...pixels([140, 80, 65], 200)],
      [...pixels(gray, 550), ...pixels([65, 122, 158], 400), ...pixels(yellow, 50)],
      [...pixels(gray, 820), ...pixels([65, 122, 158], 90), ...pixels(yellow, 90)],
      [...pixels(pale, 600), ...pixels(skin, 400), ...pixels([66, 122, 158], 300, 0)],
    ]) expect(coverPalette(px)?.automaticNeutral).toBe(true)
  })

  it('не обесцвечивает приглушенные светлые стены и темный насыщенный пол при черной рамке', () => {
    // Синтетическая пятицветная проба: доли кластеров округлены из реального отчета.
    // Не храним оригинальную обложку в репозитории и не привязываемся к геометрии.
    const px = mutedFrameCover
    for (const sample of [px, Array.from({ length: px.length / 4 }, (_, n) =>
      px.slice(px.length - 4 * (n + 1), px.length - 4 * n)).flat()]) {
      const info = coverPalette(sample)!
      expect(info.automaticNeutral).toBe(false)
      expect(info.accent).toEqual([72, 20, 23])
      expect(info.base).not.toBeNull()
      const theme = themeFrom(info.accent, 'classic', false, {
        strength: 'medium', lightness: info.lightness, confirmedColor: true,
      }, { tint: 'duo', tone: info.base })
      expect(theme.mono).toBe(false)
      expect(theme.lch.bg.c).toBeGreaterThan(0)
      expect(keepsContrast(theme, themeFrom(null, 'classic', false))).toBe(true)
    }
    // Одно пастельное поле, монохромная рамка или маленький яркий логотип — не исключение.
    for (const sample of [
      [...pixels([2, 1, 2], 387), ...pixels([203, 184, 167], 613)],
      [...pixels(pale, 530), ...pixels(ink, 170), ...pixels(skin, 300)],
      [...pixels(gray, 387), ...pixels([203, 184, 167], 563), ...pixels([72, 20, 23], 50)],
      [...pixels(ink, 387), ...pixels([174, 174, 174], 493), ...pixels([72, 20, 23], 120)],
    ]) expect(coverPalette(sample)?.automaticNeutral).toBe(true)
  })

  it('одно яркое поле цвета на трети обложки отличается от кожи и маленького логотипа', () => {
    for (const hue of [[35, 67, 175], [181, 35, 53]] as RGB[]) {
      expect(coverPalette([...pixels(pale, 600), ...pixels(hue, 400)])?.automaticNeutral).toBe(false)
      expect(coverPalette([...pixels(pale, 800), ...pixels(hue, 200)])?.automaticNeutral).toBe(true)
    }
  })

  it('сохраняет холодное поле с темными синими полутонами, не усиливает шум и не окрашивает светлый портрет', () => {
    const info = coverPalette(coldPortrait)!
    expect(info.automaticNeutral).toBe(false)
    expect(rgbToOklch(info.base!).h).toBeGreaterThan(190)
    expect(rgbToOklch(info.base!).h).toBeLessThan(285)
    expect(rgbToOklch(info.accent!).h).toBeGreaterThan(190)
    expect(rgbToOklch(info.accent!).h).toBeLessThan(285)
    for (const px of [
      [...pixels([22, 23, 28], 70), ...pixels([40, 36, 32], 30)],
      [...pixels([2, 1, 11], 60), ...pixels(gray, 35), ...pixels(yellow, 5)],
      portrait,
    ]) expect(coverPalette(px)?.automaticNeutral).toBe(true)
    // Слабая абсолютная хрома не должна погасить большое, явно цветное темное поле.
    expect(coverPalette(pixels([15, 26, 34], 100))?.automaticNeutral).toBe(false)
    // Ручной/локальный цвет без подтверждения площади по-прежнему нейтрален.
    expect(themeFrom(info.accent, 'classic').mono).toBe(true)
    for (const surface of Object.keys(SURFACES) as Surface[]) {
      for (const light of [false, true]) {
        for (const strength of COVER_STRENGTHS) {
          for (const tint of TINTS) {
            const theme = themeFrom(info.accent, surface, light, { strength, lightness: info.lightness, confirmedColor: true }, { tint, tone: info.base })
            expect(theme.mono).toBe(false)
            expect(theme.lch.bg.c).toBeGreaterThan(0)
            expect(keepsContrast(theme, themeFrom(null, surface, light))).toBe(true)
          }
        }
      }
    }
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
    const portraitLoad = load('white-portrait')
    data = portrait
    requests[3].onload!(new Event('load'))
    await portraitLoad
    expect(theme.accent).toBeNull()
    expect(await colorOf('white-portrait')).toEqual(skin)
    expect(vars.get('--tint')).toMatch(/0\.000 0/)
    expect(classes.has('neutral-cover')).toBe(true)
    await load('white-portrait', false)
    expect(classes.has('neutral-cover')).toBe(false)
    expect(vars.get('--accent')).toBe(themeFrom([62, 207, 142], 'classic').vars['--accent'])
    await load('replacement')
    const a = load('dark-a')
    const b = load('dark-b')
    const last = load('dark-c')
    expect(classes.has('neutral-cover')).toBe(true)
    data = pixels([32, 14, 14], 100)
    requests[6].onload!(new Event('load'))
    await last
    expect(classes.has('neutral-cover')).toBe(false)
    const red = vars.get('--bg')
    data = pixels([14, 21, 40], 100)
    requests[5].onload!(new Event('load'))
    requests[4].onload!(new Event('load'))
    await Promise.all([a, b])
    expect(vars.get('--bg')).toBe(red)
    const cold = load('cold-portrait')
    data = coldPortrait
    requests[7].onload!(new Event('load'))
    await cold
    expect(classes.has('neutral-cover')).toBe(false)
    expect(theme.accent).not.toBeNull()
    expect(vars.get('--bg')).not.toMatch(/0\.000 0/)
    const mixed = load('mixed-art')
    data = mixedCover
    requests[8].onload!(new Event('load'))
    await mixed
    expect(classes.has('neutral-cover')).toBe(false)
    expect(theme.accent).not.toBeNull()
    await load('mixed-art', false)
    expect(vars.get('--accent')).toBe(themeFrom([62, 207, 142], 'classic').vars['--accent'])
    const framed = load('muted-frame')
    data = mutedFrameCover
    requests[9].onload!(new Event('load'))
    await framed
    expect(classes.has('neutral-cover')).toBe(false)
    expect(theme.accent).toEqual([72, 20, 23])
    expect(vars.get('--player-matte-dark')).not.toMatch(/0\.000 0/)
    // При возврате к прежнему адресу повторная загрузка может опередить первую.
    const old = load('same-url')
    await load('replacement')
    const fresh = load('same-url')
    data = pixels([42, 60, 149], 50)
    requests[11].onload!(new Event('load'))
    await fresh
    const coldBg = vars.get('--bg')
    data = pixels([72, 20, 23], 50)
    requests[10].onload!(new Event('load'))
    await old
    expect(vars.get('--bg')).toBe(coldBg)
    expect(await colorOf('same-url')).toEqual([42, 60, 149])
    await load('same-url')
    expect(vars.get('--bg')).toBe(coldBg)
    // Первая загрузка завершилась до повторной, а повторная не удалась.
    // Следующая попытка должна снова прочитать картинку.
    const first = load('retry-url')
    await load('replacement')
    const second = load('retry-url')
    requests[12].onload!(new Event('load'))
    await first
    requests[13].onerror!(new Event('error'))
    await second
    const third = load('retry-url')
    data = pixels([42, 60, 149], 50)
    requests[14].onload!(new Event('load'))
    await third
    expect(await colorOf('retry-url')).toEqual([42, 60, 149])
    await load(null)
    expect(classes.has('neutral-cover')).toBe(false)
  } finally {
    vi.unstubAllGlobals()
    vi.useRealTimers()
  }
})

it.each([
  { dark: [32, 14, 14] as RGB, glow: [122, 24, 28] as RGB, hue: 25 },
  { dark: [14, 21, 40] as RGB, glow: [29, 52, 140] as RGB, hue: 265 },
])('сохраняет тёмное поле $dark и контраст при разной силе цвета', ({ dark, glow, hue }) => {
  const info = coverPalette([...pixels(dark, 72), ...pixels(glow, 23), ...pixels(ink, 5)])!
  expect(info.automaticNeutral).toBe(false)
  for (const strength of COVER_STRENGTHS) {
    const theme = themeFrom(info.accent, 'classic', false, { strength, lightness: info.lightness }, { tint: 'full', tone: info.base })
    expect(theme.lch.bg.c).toBeGreaterThan(0)
    expect(Math.abs(theme.lch.bg.h - hue)).toBeLessThan(30)
    expect(keepsContrast(theme, themeFrom(null, 'classic', false))).toBe(true)
  }
})
