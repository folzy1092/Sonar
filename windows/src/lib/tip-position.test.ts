import { describe, expect, it } from 'vitest'
import { HOLE_PAD, TIP_GAP, WINDOW_MARGIN, holeRect, isRectVisible, placeTip, type Rect, type Size } from './tip-position'

const win: Size = { width: 1200, height: 800 }
const card: Size = { width: 300, height: 150 }

const rect = (left: number, top: number, width = 44, height = 44): Rect => ({ left, top, width, height })

/** Карточка целиком в окне и (если места хватает) не залезает на вырез. */
function expectSane(p: ReturnType<typeof placeTip>, size: Size, w: Size, mayOverlap = false) {
  expect(p.left).toBeGreaterThanOrEqual(WINDOW_MARGIN)
  expect(p.top).toBeGreaterThanOrEqual(WINDOW_MARGIN)
  expect(p.left + size.width).toBeLessThanOrEqual(w.width - WINDOW_MARGIN)
  expect(p.top + size.height).toBeLessThanOrEqual(w.height - WINDOW_MARGIN)
  if (mayOverlap) return
  const apart =
    p.left >= p.hole.left + p.hole.width ||
    p.left + size.width <= p.hole.left ||
    p.top >= p.hole.top + p.hole.height ||
    p.top + size.height <= p.hole.top
  expect(apart).toBe(true)
}

describe('holeRect', () => {
  it('добавляет поля вокруг элемента', () => {
    expect(holeRect(rect(100, 100, 40, 20), win)).toEqual({
      left: 100 - HOLE_PAD,
      top: 100 - HOLE_PAD,
      width: 40 + 2 * HOLE_PAD,
      height: 20 + 2 * HOLE_PAD,
    })
  })

  it('у края окна поля обрезаются по окну', () => {
    expect(holeRect(rect(2, 3, 40, 40), win)).toEqual({ left: 0, top: 0, width: 2 + 40 + HOLE_PAD, height: 3 + 40 + HOLE_PAD })
    const hole = holeRect(rect(win.width - 30, win.height - 30, 30, 30), win)
    expect(hole.left + hole.width).toBe(win.width)
    expect(hole.top + hole.height).toBe(win.height)
  })
})

describe('isRectVisible', () => {
  it('нулевой размер — невидим', () => {
    expect(isRectVisible(rect(10, 10, 0, 40), win)).toBe(false)
    expect(isRectVisible(rect(10, 10, 40, 0), win)).toBe(false)
  })

  it('целиком в окне — виден; целиком за окном — нет', () => {
    expect(isRectVisible(rect(10, 10), win)).toBe(true)
    expect(isRectVisible(rect(win.width + 10, 10), win)).toBe(false)
    expect(isRectVisible(rect(-100, 10), win)).toBe(false)
    expect(isRectVisible(rect(10, win.height), win)).toBe(false)
  })

  it('наполовину и больше в окне — виден, меньше — нет', () => {
    expect(isRectVisible(rect(-20, 10, 44, 44), win)).toBe(true)
    expect(isRectVisible(rect(-30, 10, 44, 44), win)).toBe(false)
  })

  it('окна нет — невидим', () => {
    expect(isRectVisible(rect(0, 0), { width: 0, height: 0 })).toBe(false)
  })
})

describe('placeTip: сторона', () => {
  it('элемент у левого края (рейл) — карточка справа, по центру элемента', () => {
    const target = rect(12, 300)
    const p = placeTip(target, card, win)
    expect(p.side).toBe('right')
    expect(p.left).toBe(p.hole.left + p.hole.width + TIP_GAP)
    expect(p.top).toBe(300 + 22 - card.height / 2)
    expectSane(p, card, win)
  })

  it('элемент у правого края — карточка слева', () => {
    const p = placeTip(rect(win.width - 56, 20), card, win)
    expect(p.side).toBe('left')
    expect(p.left + card.width).toBe(p.hole.left - TIP_GAP)
    expectSane(p, card, win)
  })

  it('элемент у верхнего края посередине — карточка снизу', () => {
    const p = placeTip(rect(580, 10, 200, 40), card, win)
    expect(p.side).toBe('bottom')
    expect(p.top).toBe(p.hole.top + p.hole.height + TIP_GAP)
    expect(p.left).toBe(580 + 100 - card.width / 2)
    expectSane(p, card, win)
  })

  it('элемент у нижнего края посередине (плеер) — карточка сверху', () => {
    const p = placeTip(rect(300, win.height - 90, 600, 80), card, win)
    expect(p.side).toBe('top')
    expect(p.top + card.height).toBe(p.hole.top - TIP_GAP)
    expectSane(p, card, win)
  })

  it('предпочтительная сторона не влезает — берётся другая', () => {
    // элемент у верхнего края посередине высокого окна, а карточка выше, чем места снизу нет
    const tall: Size = { width: 300, height: 200 }
    const small: Size = { width: 900, height: 260 }
    const p = placeTip(rect(400, 100, 100, 40), tall, small)
    expect(['top', 'left', 'right']).toContain(p.side)
    expectSane(p, tall, small)
  })

  it('угол окна: карточка не выходит за окно ни по одной оси', () => {
    for (const target of [rect(0, 0), rect(win.width - 44, 0), rect(0, win.height - 44), rect(win.width - 44, win.height - 44)]) {
      expectSane(placeTip(target, card, win), card, win)
    }
  })
})

describe('placeTip: край окна и узкие места', () => {
  it('карточка по горизонтали прижимается к полю, если элемент у края', () => {
    const p = placeTip(rect(4, 10, 60, 40), card, win)
    expect(p.left).toBeGreaterThanOrEqual(WINDOW_MARGIN)
    const q = placeTip(rect(win.width - 64, win.height - 50, 60, 40), card, win)
    expect(q.left + card.width).toBeLessThanOrEqual(win.width - WINDOW_MARGIN)
  })

  it('маленькое окно: карточка остаётся внутри (даже если на вырез не хватает места), вырез не больше окна', () => {
    const tiny: Size = { width: 360, height: 300 }
    const small: Size = { width: 330, height: 140 }
    for (const target of [rect(8, 120), rect(150, 120), rect(300, 10), rect(150, 250)]) {
      const p = placeTip(target, small, tiny)
      expectSane(p, small, tiny, true)
      expect(p.hole.left + p.hole.width).toBeLessThanOrEqual(tiny.width)
      expect(p.hole.top + p.hole.height).toBeLessThanOrEqual(tiny.height)
    }
  })

  it('карточка больше окна: стоит у верхнего левого поля и не уходит в минус', () => {
    const p = placeTip(rect(100, 100), { width: 500, height: 400 }, { width: 400, height: 300 })
    expect(p.left).toBe(WINDOW_MARGIN)
    expect(p.top).toBeGreaterThanOrEqual(WINDOW_MARGIN)
  })
})
