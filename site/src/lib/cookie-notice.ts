// Плашка про cookie: «Понятно» помнится в localStorage браузера, на сервер ничего не уходит (docs/CONTEXT.md, сайт).
// Выбора «принять / отклонить» нет сознательно: рекламных и аналитических cookie на сайте нет, служебные ставятся после входа.

export const COOKIE_ACK_KEY = 'sonar-cookie-ok'

type ReadStorage = Pick<Storage, 'getItem'>
type WriteStorage = Pick<Storage, 'setItem'>

/** Хранилище браузера или null: в приватном режиме и при запрете данных сайта доступ к нему бросает ошибку. */
export function browserStorage(): Storage | null {
  try {
    return window.localStorage
  } catch {
    return null
  }
}

/** Уже нажимали «Понятно»? Закрытое или сломанное хранилище — нет (плашка просто покажется снова). */
export function isCookieAcknowledged(storage: ReadStorage | null): boolean {
  try {
    return storage?.getItem(COOKIE_ACK_KEY) === '1'
  } catch {
    return false
  }
}

/** Запомнить «Понятно»; не получилось (приватный режим, квота) — молча, плашка покажется в следующий раз. */
export function acknowledgeCookies(storage: WriteStorage | null): boolean {
  try {
    if (!storage) return false
    storage.setItem(COOKIE_ACK_KEY, '1')
    return true
  } catch {
    return false
  }
}
