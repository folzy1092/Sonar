// Переход из поиска по настройкам к самому пункту (NEXT_PROMPT «Этап 0» п. 4): найти заголовок на
// открытой странице, раскрыть «Ещё настройки», если пункт там, докрутить и коротко подсветить.
import { tick } from 'svelte'
import { normalize, titleMatches } from './settings-catalog'
import { reducedMotion } from './motion'

/** Где на страницах настроек стоят заголовки пунктов (Switch, Cards, Choice, Group, Tiles…). */
const TITLE_SELECTOR = 'b, h4, .title, .caption, strong, button.theme > span:last-child'
/** Что подсвечивать — строку или блок пункта целиком. */
const ROW_SELECTOR = '.row, .block, .theme, section'
const CONTROL = 'button:not(:disabled), input:not(:disabled), select:not(:disabled), [tabindex="0"]'
/** Подсветка держится FLASH_MS и гаснет за FADE_MS (переход цвета фона — работает и с «Меньше движения»). */
const FLASH_MS = 1600
const FADE_MS = 600

/** Сначала точное совпадение («Стиль» ≠ «Стиль плеера»), потом — с начала (у заголовка бывает значок «Скоро»). */
function findTitle(root: HTMLElement, title: string): HTMLElement | null {
  const all = [...root.querySelectorAll<HTMLElement>(TITLE_SELECTOR)]
  const want = normalize(title)
  return all.find((el) => normalize(el.textContent ?? '') === want) ?? all.find((el) => titleMatches(el.textContent ?? '', title)) ?? null
}

function flash(row: HTMLElement) {
  row.classList.add('flash')
  requestAnimationFrame(() => row.classList.add('found'))
  setTimeout(() => row.classList.remove('found'), FLASH_MS)
  setTimeout(() => row.classList.remove('flash'), FLASH_MS + FADE_MS)
}

/** Reveal and wait for the real transition, including instant/reduced motion. */
export async function jumpToSetting(root: HTMLElement, title: string, current = () => true): Promise<boolean> {
  const el = findTitle(root, title)
  if (!el || !current()) return false
  const more = el.closest<HTMLElement>('[data-more]')
  if (more && !more.classList.contains('open')) {
    more.dispatchEvent(new Event('reveal'))
    await tick()
    const body = more.querySelector('.body')
    // Flush layout before querying transitions created by this update.
    body?.getBoundingClientRect()
    await Promise.allSettled((body?.getAnimations() ?? []).map(a => a.finished))
  }
  if (!current() || !root.contains(el) || el.closest('[inert]')) return false
  const row = el.closest<HTMLElement>(ROW_SELECTOR) ?? el
  const control = row.matches(CONTROL) ? row : row.querySelector<HTMLElement>(CONTROL)
  ;(control ?? row).focus({ preventScroll: true })
  el.scrollIntoView({ block: 'center', behavior: reducedMotion() ? 'auto' : 'smooth' })
  flash(row)
  return true
}
