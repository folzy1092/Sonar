// Ошибка сервиса → текст с настоящей причиной (решение владельца 2026-12-06): «Нет сети», «Сервис не ответил
// вовремя», «Не найдено: удалено или закрыто», «Нет доступа (HTTP 403)», «Нужна подписка сервиса (HTTP 402)»,
// «Сервис ограничил запросы (HTTP 429), попробуй позже», «Сервис недоступен (HTTP 503)». Название сервиса — впереди
// («Spotify: …»), если оно есть в тексте Rust.
// Rust несёт код в тексте «<сервис>: <причина> (HTTP <код>)» (providers/mod.rs `http_error`) — отсюда его и читаем.
// Те же формулировки у iPhone (Core/Providers/ServiceErrorText.swift) и Android
// (android/app/src/main/java/com/folzy/sonar/core/providers/ServiceErrorText.kt) — менять во всех местах; таблицы
// случаев в service-error.test.ts, ServiceErrorTextTests.swift и ServiceErrorTextTest.kt одинаковые.
import { t } from './i18n.svelte'

/** Что не загрузилось. «Удалено по жалобе правообладателя» — только про трек; у плейлиста и альбома — общее «не найдено». */
export type ErrorSubject = 'track' | 'list'

/** Сервисы, с названия которых начинаются тексты ошибок Rust: «Spotify: …», «SoundCloud не ответил …». */
const SERVICES = ['Spotify', 'SoundCloud', 'Яндекс Музыка', 'YouTube Music', 'YouTube', 'Apple Music']

const HTTP_CODE = /\(HTTP (\d{3})\)|\bHTTP (\d{3})\b/
const OFFLINE = /офлайн/i
const TIMEOUT = /не ответил|вовремя|timed? ?out|timeout/i
const NO_NETWORK = /нет сети|error sending request|dns error|connection (?:refused|reset|closed|aborted)|network is unreachable/i
const NOT_FOUND = /не найден|ничего не нашлось/i
const CYRILLIC = /[а-яё]/i
/** Признаки сырой технической ошибки: только им ставим «Ошибка:». Уже переведённые фразы («Account is blocked») не трогаем. */
const RAW_ERROR = /\b(?:errors?|failed|failure|status|exception|panic)\b/i
/** Текст уже с префиксом («Error: …», «Ошибка: …») — второй раз не ставим. */
const HAS_PREFIX = /^(?:error|ошибка)\s*:/i
const REMOVED = /удалено — возможно, по жалобе правообладателя/

function serviceOf(s: string): string {
  const name = SERVICES.find((n) => s.startsWith(n))
  return name ? `${t(name)}: ` : ''
}

/** Текст по коду ответа. 401 и 451 — причина Rust в переводе плюс код; 404 SoundCloud у трека — «по жалобе правообладателя». */
function byCode(code: number, s: string, subject: ErrorSubject): string {
  const svc = serviceOf(s)
  const params = { code }
  if (code === 401) return `${svc}${t('токен не подошёл или устарел')} (HTTP 401)`
  if (code === 402) return svc + t('Нужна подписка сервиса (HTTP {code})', params)
  if (code === 403) return svc + t('Нет доступа (HTTP {code})', params)
  if (code === 404) {
    if (subject === 'track' && REMOVED.test(s)) return `${svc}${t('удалено — возможно, по жалобе правообладателя')} (HTTP 404)`
    return svc + t('Не найдено: удалено или закрыто')
  }
  if (code === 429) return svc + t('Сервис ограничил запросы (HTTP {code}), попробуй позже', params)
  if (code === 451) return `${svc}${t('недоступно в твоей стране')} (HTTP 451)`
  if (code >= 500 && code < 600) return svc + t('Сервис недоступен (HTTP {code})', params)
  return svc + t('Ошибка: {what}', { what: `HTTP ${code}` })
}

/** Исходный текст ошибки (`rawError`) → причина для человека. `subject` — что грузили (по умолчанию трек). */
export function serviceErrorText(raw: string, subject: ErrorSubject = 'track'): string {
  const s = raw.trim()
  // офлайн-режим — готовая фраза Rust со своим переводом
  if (OFFLINE.test(s)) return t(s)
  const m = HTTP_CODE.exec(s)
  if (m) return byCode(Number(m[1] ?? m[2]), s, subject)
  if (TIMEOUT.test(s)) return serviceOf(s) + t('Сервис не ответил вовремя')
  if (NO_NETWORK.test(s)) return serviceOf(s) + t('Нет сети')
  // «не найден» без кода — только из ответа сервиса (Spotify отдаёт 200 с пустым плейлистом, Rust — «артист не найден»)
  if (NOT_FOUND.test(s) && serviceOf(s)) return serviceOf(s) + t('Не найдено: удалено или закрыто')
  if (!s) return t('Ошибка: {what}', { what: '?' })
  // готовые фразы (русские из Rust и уже переведённые) — как есть; «Ошибка:» только сырому техническому тексту
  if (!CYRILLIC.test(s) && RAW_ERROR.test(s) && !HAS_PREFIX.test(s)) return t('Ошибка: {what}', { what: s })
  return t(s)
}
