// Якоря подсказок первого запуска (docs/ONBOARDING.md, шаг 3): элементы настоящего интерфейса, на которые
// показывает подсказка. Не `data-tip`: этот атрибут уже занят своей всплывашкой (app/Tooltip.svelte переносит
// туда `title` и затёр бы id).
import type { Page } from '../app/router.svelte'
import type { TipId } from './onboarding-core'
import { isRectVisible, type Rect } from './tip-position'

export const TIP_ATTR = 'data-onboard-tip'

/** Какую подсказку якорит пункт навигации страницы `page` (панель, «Чёлка», заголовок): `data-onboard-tip={navTip(page)}`. */
export function navTip(page: Page): TipId | undefined {
  switch (page) {
    case 'search': return 'search'
    case 'library': return 'library'
    case 'player': return 'player'
    default: return undefined
  }
}

function rectOf(el: Element): Rect {
  const r = el.getBoundingClientRect()
  return { left: r.left, top: r.top, width: r.width, height: r.height }
}

/** Виден ли элемент глазами: не `display: none`, не `visibility: hidden`, не прозрачный. */
function shown(el: Element): boolean {
  const probe = el as Element & { checkVisibility?: (o?: { checkOpacity?: boolean; checkVisibilityCSS?: boolean }) => boolean }
  return typeof probe.checkVisibility === 'function' ? probe.checkVisibility({ checkOpacity: true, checkVisibilityCSS: true }) : true
}

export interface Anchor {
  el: Element
  rect: Rect
}

/**
 * Якорь подсказки, если он сейчас на экране. Элементов с одним id может быть несколько (плеер: пункт «Плеер» в
 * навигации и нижняя полоса) — берём последний видимый в порядке документа: нижняя полоса стоит позже навигации.
 * Один элемент может якорить несколько подсказок: id через пробел (`data-onboard-tip="settings sync"`).
 */
export function findAnchor(id: TipId): Anchor | null {
  const win = { width: window.innerWidth, height: window.innerHeight }
  const found = [...document.querySelectorAll(`[${TIP_ATTR}~="${id}"]`)]
    .filter(shown)
    .map((el) => ({ el, rect: rectOf(el) }))
    .filter((a) => isRectVisible(a.rect, win))
  return found.at(-1) ?? null
}
