// «Пульс» лайка: когда значение становится true (лайкнули), элемент коротко подпрыгивает.
// `use:pulse={liked}` — на кнопке или значке ❤ (стиль .like-pop в app.css). У сердца играет анимация
// лайка выбранного стиля (lib/like-fx.ts, appearance.anim_like); у прочих значков и в стиле `pop` —
// прежний подскок.
// Играет только после нажатия на саму кнопку: значение меняется и без пользователя — сменился трек и новый уже в
// Любимых, пришёл синк — и тогда анимации не нужно (жалоба владельца 2026-11-28: «лайк» играл при переключении трека).
import { likeFx } from './like-fx'

/** Сколько после нажатия ещё ждём, что значение станет true (лайк ставится локально — почти сразу). */
export const PRESS_WINDOW_MS = 1500

/** Играть ли анимацию: стало true из false и недавно нажимали на эту кнопку. Чистая — тест рядом. */
export function shouldPulse(prev: boolean, next: boolean, pressedAt: number, now: number): boolean {
  return next && !prev && now - pressedAt < PRESS_WINDOW_MS
}

export function pulse(node: HTMLElement, on: boolean | undefined) {
  let prev = !!on
  let pressedAt = -Infinity
  // внутри кнопки — ждём нажатия; не кнопка (строка итога скана) — подскок на любое true, как раньше
  const target = node.closest('button')
  if (!target) pressedAt = Infinity
  const pressed = () => (pressedAt = performance.now())
  target?.addEventListener('click', pressed, true)
  const end = () => node.classList.remove('like-pop')
  node.addEventListener('animationend', end)
  return {
    update(next: boolean | undefined) {
      if (!shouldPulse(prev, !!next, pressedAt, performance.now())) {
        prev = !!next
        return
      }
      if (target) pressedAt = -Infinity
      if (node.querySelector('svg.i-heart') && likeFx(node)) {
        prev = true
        return
      }
      node.classList.remove('like-pop')
      void node.offsetWidth
      node.classList.add('like-pop')
      prev = true
    },
    destroy() {
      target?.removeEventListener('click', pressed, true)
      node.removeEventListener('animationend', end)
    },
  }
}
