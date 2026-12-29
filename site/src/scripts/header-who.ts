// Кружок входа в шапке (docs/WEB_ACCOUNT.md Э12): буква, картинка, подпись и `data-who` на <html>. Зовут шапка при
// загрузке страницы и кабинет при входе и выходе, чтобы шапка не расходилась с кабинетом. Без тяжёлых импортов.
import { accountLabel, avatarSrc, nickLetter } from '../lib/header-session'

let avatarRequest = 0

/** Cookie `sonar_who` сервер не прячет от скриптов; на выходе стираем её и со своей стороны, пока ответ не пришёл или не дошёл. */
export function clearWhoCookie(): void {
  document.cookie = 'sonar_who=; Max-Age=0; Path=/; Secure; SameSite=Lax'
}

/** `nick` — ник вошедшего (уже проверенный `readWho`) или `null`: тогда возвращаем «Войти» и чистим кружок. */
export function applyWho(nick: string | null): void {
  const root = document.documentElement
  const me = document.querySelector<HTMLAnchorElement>('[data-hdr-me]')
  const letter = me?.querySelector<HTMLElement>('[data-hdr-letter]') ?? null
  const img = me?.querySelector<HTMLImageElement>('[data-hdr-img]') ?? null
  if (!nick || !me) {
    delete root.dataset.who
    if (letter) letter.textContent = ''
    if (img) {
      img.onload = null
      img.onerror = null
      img.hidden = true
      img.removeAttribute('src')
    }
    return
  }
  root.dataset.who = '1'
  const label = accountLabel(nick, me.dataset.label ?? '') || nick
  me.setAttribute('aria-label', label)
  me.title = label
  if (letter) letter.textContent = nickLetter(nick)
  if (img) {
    img.hidden = true
    img.onload = () => (img.hidden = false)
    img.onerror = () => (img.hidden = true)
    img.removeAttribute('src')
    img.src = `${avatarSrc()}?v=${++avatarRequest}`
  }
}
