// Подсказки первого запуска (docs/ONBOARDING.md, шаг 3): где поставить карточку рядом с подсвеченным элементом.
// Чистая геометрия, без DOM: слой `app/onboarding/Tips.svelte` подаёт прямоугольник элемента и размеры, получает
// прямоугольник выреза в затемнении и угол карточки.

export interface Rect {
  left: number
  top: number
  width: number
  height: number
}

export interface Size {
  width: number
  height: number
}

export type Side = 'bottom' | 'top' | 'right' | 'left'

export interface TipPlacement {
  /** С какой стороны от элемента стоит карточка. */
  side: Side
  left: number
  top: number
  /** Вырез в затемнении: элемент с полями, не выходит за окно. */
  hole: Rect
}

/** Поле вокруг элемента в вырезе. */
export const HOLE_PAD = 6
/** Просвет между вырезом и карточкой. */
export const TIP_GAP = 14
/** Ближе этого к краю окна карточку не ставим. */
export const WINDOW_MARGIN = 12
/** Доля окна от края: элемент в такой полосе (рейл у левого края и т. п.) — карточка уходит вглубь окна. */
const EDGE_BAND = 0.25
/** Доля площади элемента, которая должна лежать в окне, чтобы подсвечивать его. */
const MIN_VISIBLE_SHARE = 0.5

const clamp = (value: number, min: number, max: number) => Math.max(min, Math.min(value, Math.max(min, max)))

/** Элемент можно подсвечивать: ненулевой размер и не меньше половины площади лежит в окне. */
export function isRectVisible(rect: Rect, win: Size): boolean {
  if (!(rect.width > 0) || !(rect.height > 0) || !(win.width > 0) || !(win.height > 0)) return false
  const w = Math.min(rect.left + rect.width, win.width) - Math.max(rect.left, 0)
  const h = Math.min(rect.top + rect.height, win.height) - Math.max(rect.top, 0)
  if (w <= 0 || h <= 0) return false
  return (w * h) / (rect.width * rect.height) >= MIN_VISIBLE_SHARE
}

/** Вырез: элемент с полями, обрезанный по окну. */
export function holeRect(target: Rect, win: Size, pad: number = HOLE_PAD): Rect {
  const left = Math.max(0, target.left - pad)
  const top = Math.max(0, target.top - pad)
  const right = Math.min(win.width, target.left + target.width + pad)
  const bottom = Math.min(win.height, target.top + target.height + pad)
  return { left, top, width: Math.max(0, right - left), height: Math.max(0, bottom - top) }
}

/** Порядок сторон: сначала в сторону от ближайшего края окна (рейл слева — карточка справа, плеер снизу — сверху). */
function preferredSides(hole: Rect, win: Size): Side[] {
  const cx = hole.left + hole.width / 2
  const cy = hole.top + hole.height / 2
  if (cx < win.width * EDGE_BAND) return ['right', 'bottom', 'top', 'left']
  if (cx > win.width * (1 - EDGE_BAND)) return ['left', 'bottom', 'top', 'right']
  return cy > win.height / 2 ? ['top', 'bottom', 'right', 'left'] : ['bottom', 'top', 'right', 'left']
}

/** Сколько места с этой стороны выреза до края окна (за вычетом просвета и поля). */
function room(side: Side, hole: Rect, win: Size): number {
  const pad = TIP_GAP + WINDOW_MARGIN
  switch (side) {
    case 'bottom': return win.height - (hole.top + hole.height) - pad
    case 'top': return hole.top - pad
    case 'right': return win.width - (hole.left + hole.width) - pad
    case 'left': return hole.left - pad
  }
}

const needed = (side: Side, card: Size) => (side === 'bottom' || side === 'top' ? card.height : card.width)

/**
 * Куда поставить карточку. Берётся первая сторона из предпочтительных, где она целиком влезает; не влезает нигде
 * (крошечное окно) — сторона с самым большим запасом, карточка прижимается к краю окна.
 */
export function placeTip(target: Rect, card: Size, win: Size): TipPlacement {
  const hole = holeRect(target, win)
  const order = preferredSides(hole, win)
  const side = order.find((s) => room(s, hole, win) >= needed(s, card)) ?? order.reduce((best, s) => (room(s, hole, win) > room(best, hole, win) ? s : best))
  const cx = hole.left + hole.width / 2
  const cy = hole.top + hole.height / 2
  const maxLeft = win.width - card.width - WINDOW_MARGIN
  const maxTop = win.height - card.height - WINDOW_MARGIN
  if (side === 'bottom' || side === 'top') {
    const top = side === 'bottom' ? hole.top + hole.height + TIP_GAP : hole.top - TIP_GAP - card.height
    return { side, hole, left: clamp(cx - card.width / 2, WINDOW_MARGIN, maxLeft), top: clamp(top, WINDOW_MARGIN, maxTop) }
  }
  const left = side === 'right' ? hole.left + hole.width + TIP_GAP : hole.left - TIP_GAP - card.width
  return { side, hole, left: clamp(left, WINDOW_MARGIN, maxLeft), top: clamp(cy - card.height / 2, WINDOW_MARGIN, maxTop) }
}
