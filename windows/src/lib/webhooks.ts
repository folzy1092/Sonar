// Вебхуки (docs/PACK_2.md §8, API.md §7 «Вебхуки»): сервер шлёт POST на адрес пользователя, когда трек начался
// или попал в Любимые. Адрес проверяет сервер (https, без внутренних адресов) — здесь только разбор ответов
// и подписи для экрана: что показать про последнюю доставку.
export const WEBHOOK_EVENTS = ['track.started', 'track.liked'] as const
export type WebhookEvent = (typeof WEBHOOK_EVENTS)[number]

export interface Webhook {
  id: string
  url: string
  events: WebhookEvent[]
  enabled: boolean
  fails: number
  last_status: number | null
  last_error: string | null
  last_at: number | null
  discord: boolean
}

export interface WebhookList {
  items: Webhook[]
  max: number
}

const ID_RE = /^[0-9a-f]{16}$/
const isEvent = (v: unknown): v is WebhookEvent => WEBHOOK_EVENTS.includes(v as WebhookEvent)
const num = (v: unknown) => (typeof v === 'number' && Number.isFinite(v) ? v : null)

/** Один вебхук из ответа сервера; битый — null. */
export function parseWebhook(raw: unknown): Webhook | null {
  if (!raw || typeof raw !== 'object') return null
  const r = raw as Record<string, unknown>
  if (typeof r.id !== 'string' || !ID_RE.test(r.id) || typeof r.url !== 'string' || !r.url.startsWith('https://')) return null
  const events = Array.isArray(r.events) ? r.events.filter(isEvent) : []
  return {
    id: r.id,
    url: r.url,
    events,
    enabled: r.enabled !== false,
    fails: num(r.fails) ?? 0,
    last_status: num(r.last_status),
    last_error: typeof r.last_error === 'string' ? r.last_error.slice(0, 200) : null,
    last_at: num(r.last_at),
    discord: r.discord === true,
  }
}

/** `GET /webhooks` → список (не больше трёх, как сервер). */
export function parseWebhooks(raw: unknown): WebhookList {
  const r = (raw && typeof raw === 'object' ? raw : {}) as Record<string, unknown>
  const max = num(r.max) ?? 3
  const items = (Array.isArray(r.items) ? r.items : []).map(parseWebhook).filter((w): w is Webhook => w !== null)
  return { items: items.slice(0, max), max }
}

export type LastResult =
  | { kind: 'never' }
  | { kind: 'ok'; status: number }
  | { kind: 'redirect'; status: number }
  | { kind: 'http'; status: number }
  | { kind: 'timeout' }
  | { kind: 'blocked' }
  | { kind: 'network'; error: string }

/** Последняя доставка — в вид для подписи (тексты сервера по-русски, поэтому разбираем по коду). */
export function lastResult(w: Pick<Webhook, 'last_status' | 'last_error' | 'last_at'>): LastResult {
  if (w.last_at === null) return { kind: 'never' }
  const s = w.last_status ?? 0
  if (s >= 200 && s < 300) return { kind: 'ok', status: s }
  if (s >= 300 && s < 400) return { kind: 'redirect', status: s }
  if (s > 0) return { kind: 'http', status: s }
  const e = w.last_error ?? ''
  if (e.startsWith('Не ответил')) return { kind: 'timeout' }
  if (e.includes('внутренн')) return { kind: 'blocked' }
  return { kind: 'network', error: e }
}

/** Адрес для строки списка: схема и путь без хвоста (в адресе Discord и Home Assistant — секрет получателя). */
export function shortUrl(url: string): string {
  // Сервер уже прислал маску `https://хост/.../хвост` (или заглушку) — показываем как есть, без схемы и без «…»
  const masked = /^https:\/\/([^/]+\/\.\.\.(?:\/.*)?)$/.exec(url)
  if (masked) return masked[1]
  try {
    const u = new URL(url)
    const path = u.pathname.length > 1 ? `/${u.pathname.split('/').filter(Boolean)[0] ?? ''}/…` : ''
    return `${u.host}${path}`
  } catch {
    return url.slice(0, 40)
  }
}
