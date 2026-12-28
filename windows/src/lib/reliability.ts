// Локальная очередь добровольной статистики запусков (API.md §5ж, контракт v2). Здесь нет журнала и сведений о
// пользователе: идентификатора установки клиент не присылает, псевдоним считает сервер.
// Правила очереди и вытеснения — общие для ПК, iPhone и Android: менять в обоих местах (ios/…/Reliability*, android/…).
import { currentDesktop } from './desktop-platform'

export type Outcome = 'start' | 'clean' | 'crash'
export type CrashCategory = 'native' | 'managed' | 'fatal' | 'other'
export type LaunchEvent = {
  event_id: string
  observation_id: string
  kind: Outcome
  occurred_at: number
  observation_started_at: number
  platform: 'windows' | 'macos'
  app_version: string
  build_id: string
  channel: 'release' | 'beta' | 'dev'
  os_major: number
  device_family: 'windows_pc' | 'mac'
  category?: CrashCategory
  fingerprint?: string
}
export type LaunchQueue = { v: 2; events: LaunchEvent[] }
/** Исход из маркера прошлого запуска (Rust `reliability_previous`). */
export type MarkerOutcome = { kind: 'clean' | 'crash'; occurred_at: number; category?: string; fingerprint?: string }

export const MAX_EVENTS = 100
export const MAX_AGE_MS = 14 * 24 * 60 * 60 * 1000
/** Исход допускается не позже 7 суток после старта; столько же клиент держит незакрытое наблюдение. */
export const MAX_OUTCOME_DELAY_MS = 7 * 24 * 60 * 60 * 1000
export const MAX_OPEN_MS = MAX_OUTCOME_DELAY_MS
/** Сервер принимает событие не позже текущего времени плюс 5 минут. */
export const MAX_FUTURE_MS = 5 * 60 * 1000
export const MAX_BATCH_EVENTS = 50
export const MAX_BATCH_BYTES = 32 * 1024
export const QUEUE_VERSION = 2
const MAX_RAW_CHARS = 200_000
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/
const VERSION = /^\d{1,9}(?:\.\d{1,9}){1,3}$/
const BUILD = /^\d{1,20}$/
const HASH = /^[0-9a-f]{64}$/
const CATEGORIES: readonly string[] = ['native', 'managed', 'fatal', 'other']
const fields = ['event_id', 'observation_id', 'kind', 'occurred_at', 'observation_started_at', 'platform', 'app_version', 'build_id', 'channel', 'os_major', 'device_family']
const record = (v: unknown): v is Record<string, unknown> => typeof v === 'object' && v !== null && !Array.isArray(v)
const uuid = (v: unknown): v is string => typeof v === 'string' && UUID.test(v)
const safeInt = (v: unknown): v is number => typeof v === 'number' && Number.isSafeInteger(v)

/** Даже сохранённую очередь проверяем заново: неизвестные поля могут содержать личные данные. */
export function validEvent(v: unknown, now: number): v is LaunchEvent {
  if (!record(v)) return false
  const kind = v.kind
  if (kind !== 'start' && kind !== 'clean' && kind !== 'crash') return false
  const allowed = kind === 'crash' ? [...fields, 'category', 'fingerprint'] : fields
  if (Object.keys(v).length !== allowed.length || !Object.keys(v).every((key) => allowed.includes(key))) return false
  if (!safeInt(v.occurred_at) || !safeInt(v.observation_started_at)) return false
  const started = v.observation_started_at
  return uuid(v.event_id) && uuid(v.observation_id)
    && started >= 0 && now - started <= MAX_AGE_MS
    && started <= v.occurred_at && v.occurred_at <= now + MAX_FUTURE_MS
    && v.occurred_at - started <= MAX_OUTCOME_DELAY_MS
    && (kind !== 'start' || started === v.occurred_at)
    && typeof v.app_version === 'string' && v.app_version.length <= 32 && VERSION.test(v.app_version)
    && typeof v.build_id === 'string' && BUILD.test(v.build_id)
    && (v.channel === 'release' || v.channel === 'beta' || v.channel === 'dev')
    && typeof v.os_major === 'number' && Number.isInteger(v.os_major) && v.os_major >= 0 && v.os_major <= 999
    && ((v.platform === 'windows' && v.device_family === 'windows_pc') || (v.platform === 'macos' && v.device_family === 'mac'))
    && (kind !== 'crash' || (typeof v.category === 'string' && CATEGORIES.includes(v.category)
      && typeof v.fingerprint === 'string' && HASH.test(v.fingerprint)))
}

/** Незакрытое наблюдение: старт без исхода, не старше 7 суток. */
export function openObservation(v: unknown, now: number): v is LaunchEvent {
  return validEvent(v, now) && v.kind === 'start' && now - v.occurred_at <= MAX_OPEN_MS
}

export function emptyQueue(): LaunchQueue { return { v: QUEUE_VERSION, events: [] } }

/** Вытеснение при переполнении: целиком самое старое наблюдение, наблюдения со сбоем — в последнюю очередь. */
export function evict(events: readonly LaunchEvent[]): LaunchEvent[] {
  let rest = [...events]
  while (rest.length > MAX_EVENTS) {
    const crashed = new Set(rest.filter((e) => e.kind === 'crash').map((e) => e.observation_id))
    const started = new Map<string, number>()
    for (const e of rest) if (!started.has(e.observation_id)) started.set(e.observation_id, e.observation_started_at)
    const ids = [...started.keys()]
    const pool = ids.some((id) => !crashed.has(id)) ? ids.filter((id) => !crashed.has(id)) : ids
    // при равных временах — тот, кто раньше попал в очередь (порядок обхода Map сохраняет вставку)
    const victim = pool.reduce((a, b) => (started.get(b)! < started.get(a)! ? b : a))
    rest = rest.filter((e) => e.observation_id !== victim)
  }
  return rest
}

/** Оставить проверенные события без дублей (по порядку), затем уложить в лимит 100. */
export function pruneEvents(events: readonly unknown[], now: number): LaunchEvent[] {
  const ids = new Set<string>()
  const valid = events.filter((event): event is LaunchEvent => {
    if (!validEvent(event, now) || ids.has(event.event_id)) return false
    ids.add(event.event_id)
    return true
  })
  return evict(valid)
}

/** Нет согласия или очередь старой версии (v1 с псевдонимом установки) — пустая очередь, ничего не восстанавливаем. */
export function parseQueue(raw: string, consent: boolean, now: number): LaunchQueue {
  if (!consent || !raw || raw.length > MAX_RAW_CHARS) return emptyQueue()
  try {
    const value: unknown = JSON.parse(raw)
    if (!record(value) || value.v !== QUEUE_VERSION || !Array.isArray(value.events)) return emptyQueue()
    return { v: QUEUE_VERSION, events: pruneEvents(value.events, now) }
  } catch { return emptyQueue() }
}

/** Новая очередь с событием; `null` — нет согласия, событие неверно или уже есть. Старую очередь не меняет. */
export function enqueue(queue: LaunchQueue, event: LaunchEvent, consent: boolean, now: number): LaunchQueue | null {
  if (!consent || !validEvent(event, now) || queue.events.some((e) => e.event_id === event.event_id)) return null
  return { v: QUEUE_VERSION, events: pruneEvents([...queue.events, event], now) }
}

/** Убираем лишь отправленные события, добавленные во время запроса сохраняются. */
export function acknowledge(queue: LaunchQueue, eventIds: readonly string[]): LaunchQueue {
  const ids = new Set(eventIds)
  return { v: QUEUE_VERSION, events: queue.events.filter((event) => !ids.has(event.event_id)) }
}

const byteLength = (text: string): number => new TextEncoder().encode(text).length

/** Тело запроса и его размер: так же считает сервер (по фактическому телу). */
export function batchBody(events: readonly LaunchEvent[]): { v: 2; events: LaunchEvent[] } {
  return { v: QUEUE_VERSION, events: [...events] }
}

/** Первая пачка очереди: не больше 50 событий и 32 КиБ JSON. */
export function takeBatch(events: readonly LaunchEvent[]): LaunchEvent[] {
  const batch: LaunchEvent[] = []
  for (const event of events) {
    if (batch.length >= MAX_BATCH_EVENTS) break
    if (byteLength(JSON.stringify(batchBody([...batch, event]))) > MAX_BATCH_BYTES) break
    batch.push(event)
  }
  return batch
}

export type StartMetadata = Pick<LaunchEvent, 'app_version' | 'build_id' | 'channel' | 'os_major'>

export function startEvent(meta: StartMetadata, eventId: string, observationId: string, startedAt: number): LaunchEvent {
  return {
    event_id: eventId, observation_id: observationId, kind: 'start', occurred_at: startedAt, observation_started_at: startedAt,
    platform: currentDesktop, app_version: meta.app_version, build_id: meta.build_id, channel: meta.channel, os_major: meta.os_major,
    device_family: currentDesktop === 'macos' ? 'mac' : 'windows_pc',
  }
}

/**
 * Событие исхода для открытого наблюдения: поля берутся из его старта, исход — из маркера. `null`, если исход вне окна
 * (раньше старта, позже 7 суток после него, из будущего) или наблюдение уже просрочено.
 */
export function outcomeEvent(start: LaunchEvent, outcome: MarkerOutcome, eventId: string, now: number): LaunchEvent | null {
  if (start.kind !== 'start' || !safeInt(outcome.occurred_at)) return null
  const delay = outcome.occurred_at - start.observation_started_at
  if (delay < 0 || delay > MAX_OUTCOME_DELAY_MS || outcome.occurred_at > now + MAX_FUTURE_MS) return null
  if (now - start.observation_started_at > MAX_OPEN_MS) return null
  const base = { ...start, event_id: eventId, occurred_at: outcome.occurred_at }
  if (outcome.kind === 'clean') return { ...base, kind: 'clean' }
  if (outcome.kind !== 'crash' || !CATEGORIES.includes(outcome.category ?? '')) return null
  return { ...base, kind: 'crash', category: outcome.category as CrashCategory, fingerprint: outcome.fingerprint }
}
