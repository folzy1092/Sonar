import type { Lang } from '../i18n'

/** GET /status/users передаёт только общее число пользователей. */
export function parseUserCount(json: unknown): number | null {
  if (!json || typeof json !== 'object' || !('users' in json) || Object.keys(json).length !== 1) return null
  const n = json.users
  return typeof n === 'number' && Number.isSafeInteger(n) && n > 0 ? n : null
}

/** «Пользователей: 1 234» — шаблон из словаря, число с разделителями тысяч по языку страницы. */
export function usersText(template: string, n: number, lang: Lang): string {
  return template.replace(/\{n\}/g, new Intl.NumberFormat(lang).format(n))
}
