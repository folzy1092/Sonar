import { describe, expect, it } from 'vitest'
import { clipLayout, frameHeight, FRAME_SHARE, PAD_X, type ClipLayoutInput } from './clip-layout'

// высоты частей — как их измеряет полноэкранный плеер на 100 % (нижняя панель, чёлки, строки, подписи, ползунок)
const parts = { footer: 78, notchW: 150, notchH: 36, lineCurrent: 28, lineNext: 20, metaFull: 45, metaCompact: 24, seek: 16 }
const at = (width: number, height: number, extra: Partial<ClipLayoutInput> = {}) => clipLayout({ width, height, ...parts, ...extra })
const noText = { lineCurrent: 0, lineNext: 0 }

const SIZES: [string, number, number][] = [
  ['1280×720', 1280, 720],
  ['1322×761', 1322, 761],
  ['1920×1080', 1920, 1080],
  ['1920×1080 на 125 % (CSS 1536×864)', 1536, 864],
  ['1322×761 на 125 % (CSS 1058×609)', 1058, 609],
]

describe('кадр клипа: формула спеки', () => {
  it('min(0,85·H, H − резерв, ширина·9/16): 1080 при резерве 200 → 880, 761 при резерве 170 → 591', () => {
    expect(frameHeight(1080, 200, 1920 - 2 * PAD_X)).toBe(880)
    expect(frameHeight(761, 170, 1322 - 2 * PAD_X)).toBe(591)
    // окно узкое — кадр по ширине, а не по высоте
    expect(frameHeight(1080, 200, 800)).toBe(450)
    // резерв больше окна — нулевой кадр, а не отрицательный
    expect(frameHeight(300, 400, 1000)).toBe(0)
  })
})

describe('кадр клипа: всё влезает без обрезки и прокрутки', () => {
  for (const [name, w, h] of SIZES) {
    for (const [label, extra] of [['со словами', {}], ['без слов', noText], ['весь текст сбоку', { side: true }]] as const) {
      it(`${name}, ${label}`, () => {
        const l = at(w, h, extra)
        expect(l.used).toBeLessThanOrEqual(h)
        expect(l.frameH).toBeLessThanOrEqual(Math.floor(FRAME_SHARE * h))
        expect(l.frameW).toBeLessThanOrEqual(w - 2 * PAD_X)
        expect(Math.abs(l.frameW / l.frameH - 16 / 9)).toBeLessThan(0.01)
        // кадр не заходит под чёлки: либо по бокам хватает места, либо он начинается ниже них
        const side = 'side' in extra ? PAD_X : (w - l.frameW) / 2
        if (side < parts.notchW + 8) expect(l.top).toBeGreaterThanOrEqual(parts.notchH + 8)
        if ('side' in extra) expect(l.textW).toBeGreaterThan(200)
        else expect(l.textW).toBe(0)
      })
    }
  }

  it('без потолка 960: на 1920×1080 кадр шире 960', () => {
    const l = at(1920, 1080)
    expect(l.frameW).toBeGreaterThan(960)
    expect(l.rows).toBe(3)
    expect(l.compact).toBe(false)
  })

  it('без слов резерв под строки снят — кадр крупнее, чем со словами', () => {
    for (const [, w, h] of SIZES) expect(at(w, h, noText).frameH).toBeGreaterThan(at(w, h).frameH)
    expect(at(1322, 761, noText).rows).toBe(0)
    expect(at(1322, 761, noText).linesH).toBe(0)
  })
})

describe('освободившееся место, когда управление скрыто', () => {
  for (const [label,w,h] of SIZES) it(label, () => {
    const shown = at(w,h), idle = at(w,h,{idle:true})
    expect(idle.frameH).toBeGreaterThan(shown.frameH)
    expect(idle.used).toBeLessThanOrEqual(h)
  })
})

describe('чёлки окна', () => {
  it('широкий кадр не заходит под чёлки: встаёт между ними или ниже — где кадр крупнее', () => {
    for (const [, w, h] of SIZES) for (const extra of [{}, noText]) {
      const l = at(w, h, extra)
      const side = (w - l.frameW) / 2
      expect(side >= parts.notchW + 8 || l.top >= parts.notchH + 8).toBe(true)
    }
    // 1058×609 без слов: опустить кадр под чёлки дало бы 402 px, между чёлками он выше
    expect(at(1058, 609, noText)).toMatchObject({ top: 12 })
    expect(at(1058, 609, noText).frameH).toBeGreaterThan(402)
  })
})

describe('тесное окно: меньше строк текста → подписи в одну строку → меньше кадр', () => {
  it('1322×761 — три строки, высота включает две более мелкие соседние строки', () => {
    expect(at(1322, 761)).toMatchObject({ rows: 3, compact: false, linesH: parts.lineCurrent + 2 * parts.lineNext })
  })
  it.each([[1296, 821], [1280, 720], [1280, 680], [1058, 609]])('%d×%d — читаемые три строки важнее увеличения кадра', (w, h) => {
    const l = at(w, h)
    expect(l).toMatchObject({ rows: 3, compact: false, linesH: parts.lineCurrent + 2 * parts.lineNext })
    expect(l.used).toBeLessThanOrEqual(h)
  })
  it('в низком окне и с крупным шрифтом оставляет целое число строк', () => {
    const l = at(900, 520, { lineCurrent: 40, lineNext: 32, footer: 94 })
    expect(l.rows).toBeLessThan(3)
    expect(l.used).toBeLessThanOrEqual(520)
    expect(l.linesH).toBe(l.rows * 40)
  })
  it('совсем низкое окно — слов нет, кадр меньше, но всё влезает', () => {
    const l = at(900, 420)
    expect(l.rows).toBe(0)
    expect(l.compact).toBe(true)
    expect(l.used).toBeLessThanOrEqual(420)
    expect(l.frameH).toBeGreaterThan(0)
  })
  it('узкое высокое окно: кадр упёрся в ширину — строки не убираем', () => {
    const l = at(800, 1000)
    expect(l.frameW).toBeLessThanOrEqual(800 - 2 * PAD_X)
    expect(l.rows).toBe(3)
  })
})
