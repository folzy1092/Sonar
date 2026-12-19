const EDGE = 8
const GAP = 10

type Rect = Pick<DOMRect, 'top' | 'bottom' | 'left' | 'right'>

/** Ограничения панели относительно кнопки; помещаем её в видимую часть окна, не задавая фиксированную высоту. */
export function menuBounds(anchor: Pick<Rect, 'top' | 'bottom' | 'right'>, viewport: Rect, maxWidth: number) {
  const top = viewport.top + EDGE
  const bottom = Math.max(top, viewport.bottom - EDGE)
  const upperEdge = Math.max(top, Math.min(bottom, anchor.top - GAP))
  const lowerEdge = Math.max(top, Math.min(bottom, anchor.bottom + GAP))
  const above = upperEdge - top
  const below = bottom - lowerEdge
  const down = below > above
  const width = Math.max(0, Math.min(maxWidth, viewport.right - viewport.left - 2 * EDGE))
  const right = Math.max(viewport.left + EDGE + width, Math.min(viewport.right - EDGE, anchor.right + EDGE))
  return {
    down, width, room: down ? below : above,
    inset: anchor.right - right,
    gap: down ? lowerEdge - anchor.bottom : anchor.top - upperEdge,
  }
}

export function boundsFor(anchor: HTMLElement, width: number) {
  const area = window.visualViewport
  const left = area?.offsetLeft ?? 0
  const top = area?.offsetTop ?? 0
  return menuBounds(anchor.getBoundingClientRect(), {
    left, top, right: left + (area?.width ?? window.innerWidth), bottom: top + (area?.height ?? window.innerHeight),
  }, width)
}

/** Следим за размерами и перемещением кнопки, пока меню открыто. */
export function watchMenuAnchor(anchor: HTMLElement, place: () => void) {
  const area = window.visualViewport
  const observer = new ResizeObserver(place)
  observer.observe(anchor)
  window.addEventListener('resize', place)
  window.addEventListener('scroll', place, true)
  area?.addEventListener('resize', place)
  area?.addEventListener('scroll', place)
  return () => {
    observer.disconnect()
    window.removeEventListener('resize', place)
    window.removeEventListener('scroll', place, true)
    area?.removeEventListener('resize', place)
    area?.removeEventListener('scroll', place)
  }
}
