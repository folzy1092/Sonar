// Ошибка сервиса → текст с настоящей причиной (решение владельца 2026-12-06): «Нет сети», «Сервис не ответил
// вовремя», «Не найдено (HTTP 404): …», «Нет доступа (HTTP 403)», «Нужна подписка сервиса (HTTP 402)»,
// «Сервис ограничил запросы (HTTP 429), попробуй позже», «Сервис недоступен (HTTP 503)», иначе «Ошибка: …».
// Rust несёт код в тексте «<сервис>: <причина> (HTTP <код>)» (providers/mod.rs `http_error`) — отсюда его и читаем.
// Те же формулировки у iPhone (Core/Providers/ServiceErrorText.swift) — менять в обоих местах.
import { t } from './i18n.svelte'

/** Сервисы, с названия которых начинаются тексты ошибок Rust: «Spotify: …», «SoundCloud не ответил …». */
const SERVICES = ['Spotify', 'SoundCloud', 'Яндекс Музыка', 'YouTube Music', 'YouTube', 'Apple Music']

const HTTP_CODE = /\(HTTP (\d{3})\)|\bHTTP (\d{3})\b/
const OFFLINE = /офлайн/i
const TIMEOUT = /не ответил|вовремя|timed? ?out|timeout/i
const NO_NETWORK = /нет сети|error sending request|dns error|connection (?:refused|reset|closed|aborted)|network is unreachable/i
const NOT_FOUND = /не найден|ничего не нашлось/i
const CYRILLIC = /[а-яё]/i

function serviceOf(s: string): string {
  const name = SERVICES.find((n) => s.startsWith(n))
  return name ? `${t(name)}: ` : ''
}

/** Текст по коду ответа; 401 и 451 — прежние переводы причины из Rust, 404 SoundCloud — «по жалобе правообладателя». */
function byCode(code: number, s: string): string {
  const svc = serviceOf(s)
  const params = { code }
  if (code === 402) return svc + t('Нужна подписка сервиса (HTTP {code})', params)
  if (code === 403) return svc + t('Нет доступа (HTTP {code})', params)
  if (code === 404) {
    const removed = /удалено — возможно, по жалобе правообладателя/.exec(s)
    if (removed) return `${svc}${t(removed[0])} (HTTP 404)`
    return svc + t('Не найдено (HTTP {code}): трек или плейлист удалён или закрыт', params)
  }
  if (code === 429) return svc + t('Сервис ограничил запросы (HTTP {code}), попробуй позже', params)
  if (code >= 500 && code < 600) return svc + t('Сервис недоступен (HTTP {code})', params)
  const legacy = /^(?:.+?): (.+) \(HTTP \d+\)$/.exec(s)
  if ((code === 401 || code === 451) && legacy) return `${svc}${t(legacy[1])} (HTTP ${code})`
  return svc + t('Ошибка: {what}', { what: `HTTP ${code}` })
}

/** Исходный текст ошибки (`rawError`) → причина для человека. */
export function serviceErrorText(raw: string): string {
  const s = raw.trim()
  // офлайн-режим — готовая фраза Rust со своим переводом
  if (OFFLINE.test(s)) return t(s)
  const m = HTTP_CODE.exec(s)
  if (m) return byCode(Number(m[1] ?? m[2]), s)
  if (TIMEOUT.test(s)) return serviceOf(s) + t('Сервис не ответил вовремя')
  if (NO_NETWORK.test(s)) return serviceOf(s) + t('Нет сети')
  // «не найден» без кода — только из ответа сервиса (Spotify отдаёт 200 с пустым плейлистом); чужие тексты не трогаем
  if (NOT_FOUND.test(s) && serviceOf(s)) return serviceOf(s) + t('Не найдено: трек или плейлист удалён или закрыт')
  // готовые русские фразы Rust переводятся как есть; сырое техническое — с «Ошибка:»
  if (!CYRILLIC.test(s)) return t('Ошибка: {what}', { what: s || '?' })
  return t(s)
}
