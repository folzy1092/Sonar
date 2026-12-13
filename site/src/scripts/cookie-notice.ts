// Плашка про cookie: по умолчанию скрыта, показывается через ~600 мс, только если «Понятно» ещё не нажимали.
import { acknowledgeCookies, browserStorage, isCookieAcknowledged } from '../lib/cookie-notice'

const SHOW_DELAY_MS = 600
const HIDE_MS = 240

export function initCookieNotice(root: HTMLElement): void {
  const storage = browserStorage()
  if (isCookieAcknowledged(storage)) {
    root.remove()
    return
  }
  const button = root.querySelector<HTMLButtonElement>('[data-cookie-ok]')
  if (!button) return
  const still = window.matchMedia('(prefers-reduced-motion: reduce)').matches

  window.setTimeout(
    () => {
      root.hidden = false
      // кадр с `hidden = false` и нулевой прозрачностью, и только потом класс — иначе появление не анимируется
      requestAnimationFrame(() => root.classList.add('is-open'))
    },
    still ? 0 : SHOW_DELAY_MS,
  )

  button.addEventListener('click', () => {
    acknowledgeCookies(storage)
    // кнопка исчезнет вместе с фокусом — отдаём его странице, чтобы клавиатурный пользователь не «провалился» в начало
    const main = document.getElementById('main')
    if (main) {
      if (!main.hasAttribute('tabindex')) main.setAttribute('tabindex', '-1')
      main.focus({ preventScroll: true })
    }
    root.classList.remove('is-open')
    if (still) root.remove()
    else window.setTimeout(() => root.remove(), HIDE_MS)
  })
}
