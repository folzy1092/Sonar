// Native Sonar account API only. Never infer a provider outage or expose raw exception text.
export const SONAR_TRANSPORT = 'Не удалось связаться с сервером Sonar. Проверь подключение к интернету или попробуй другую сеть.'
export const SONAR_SERVER_ERROR = 'Сервер Sonar ответил с ошибкой. Попробуй позже.'
export const SONAR_TLS = 'Не удалось проверить сертификат сервера Sonar. Проверь дату и время на устройстве.'
export const SONAR_REQUEST_FAILED = 'Не удалось выполнить запрос к Sonar. Попробуй еще раз.'

export const ROUTE_RU = 'Проверочный сайт доступен, но с Sonar связи нет. Попробуй другую сеть или VPN. Если VPN уже включен, проверь, не направляет ли он домены .ru напрямую.'
export const ROUTE_OTHER = 'Проверочный сайт доступен, но с Sonar связи нет. Попробуй другую сеть или проверь настройки VPN.'
const known = new Set([ROUTE_RU, ROUTE_OTHER, SONAR_TRANSPORT, SONAR_SERVER_ERROR, SONAR_REQUEST_FAILED,
  SONAR_TLS,
  'Сервер Sonar ответил ошибкой', 'Слишком много попыток — подожди немного', 'Нет доступа к сети: включён офлайн-режим'])

export function sonarFailureKey(e: unknown): string {
  const key = e instanceof Error ? e.message : e
  if (typeof key !== 'string' || !known.has(key)) return SONAR_REQUEST_FAILED
  if (key === SONAR_TRANSPORT && typeof navigator !== 'undefined' && navigator.onLine === false) return 'Нет сети'
  return key
}
