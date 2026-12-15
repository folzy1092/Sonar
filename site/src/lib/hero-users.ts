// Счётчик пользователей в герое главной: число берётся из публичного `GET /status` (поле `users`, как на странице статуса).
import type { Lang } from '../i18n'
import { parseStatus } from './status'

/** Сколько пользователей в ответе `/status`; нет поля, не число или меньше одного — null (таблетка остаётся скрытой). */
export function usersFromStatus(json: unknown): number | null {
  const n = parseStatus(json)?.people.users ?? null
  return n !== null && n >= 1 ? Math.floor(n) : null
}

/** «Пользователей: 1 234» — шаблон из словаря, число с разделителями тысяч по языку страницы. */
export function usersText(template: string, n: number, lang: Lang): string {
  return template.replace(/\{n\}/g, new Intl.NumberFormat(lang).format(n))
}

/** Адреса аватарок из ответа `/status` (до пяти, только https): пусто — в таблетке остаются значки сервисов. */
export function avatarsFromStatus(json: unknown): string[] {
  const list = (json as { avatars?: unknown } | null)?.avatars
  if (!Array.isArray(list)) return []
  return list.filter((u): u is string => typeof u === 'string' && u.startsWith('https://')).slice(0, 5)
}
