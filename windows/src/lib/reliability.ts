// Локальная очередь добровольной статистики запусков. Здесь нет журнала и сведений о пользователе.
// Данные каждой платформы должны соответствовать одному серверному контракту.
export type Outcome = 'start' | 'clean' | 'crash'
export type CrashCategory = 'native' | 'managed' | 'fatal' | 'other'
export type LaunchEvent = {
  event_id: string
  observation_id: string
  installation_id: string
  kind: Outcome
  occurred_at: number
  observation_started_at: number
  platform: 'windows'
  app_version: string
  build_id: string
  channel: 'release' | 'beta' | 'dev'
  os_major: number
  device_family: 'windows_pc'
  category?: CrashCategory
  fingerprint?: string
}
export type Identity = { build_id: string; installation_id: string; created_at: number }
export type LaunchQueue = { v: 1; identity: Identity | null; events: LaunchEvent[] }
export const MAX_EVENTS = 100
export const MAX_AGE_MS = 14 * 24 * 60 * 60 * 1000
const MAX_FUTURE_MS = 60 * 60 * 1000
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/
const VERSION = /^\d{1,9}(?:\.\d{1,9}){1,3}$/
const BUILD = /^\d{1,20}$/
const HASH = /^[0-9a-f]{64}$/
const fields = ['event_id', 'observation_id', 'installation_id', 'kind', 'occurred_at', 'observation_started_at', 'platform', 'app_version', 'build_id', 'channel', 'os_major', 'device_family']
const record = (v: unknown): v is Record<string, unknown> => typeof v === 'object' && v !== null && !Array.isArray(v)
const uuid = (v: unknown): v is string => typeof v === 'string' && UUID.test(v)
const build = (v: unknown): v is string => typeof v === 'string' && BUILD.test(v)
const timeInRange = (v: unknown, now: number): v is number =>
  typeof v === 'number' && Number.isSafeInteger(v) && v >= now - MAX_AGE_MS && v <= now + MAX_FUTURE_MS

/** Даже сохранённую очередь проверяем заново: неизвестные поля могут содержать личные данные. */
export function validEvent(v: unknown, now: number): v is LaunchEvent {
  if (!record(v)) return false
  const kind = v.kind
  if (kind !== 'start' && kind !== 'clean' && kind !== 'crash') return false
  const allowed = kind === 'crash' ? [...fields, 'category', 'fingerprint'] : fields
  if (Object.keys(v).length !== allowed.length || !Object.keys(v).every((key) => allowed.includes(key))) return false
  return uuid(v.event_id) && uuid(v.observation_id) && uuid(v.installation_id)
    && timeInRange(v.occurred_at, now) && typeof v.observation_started_at === 'number'
    && Number.isSafeInteger(v.observation_started_at) && v.observation_started_at >= 0
    && v.observation_started_at <= v.occurred_at && v.occurred_at - v.observation_started_at <= 7 * 86400_000
    && (kind !== 'start' || v.observation_started_at === v.occurred_at) && v.platform === 'windows'
    && typeof v.app_version === 'string' && v.app_version.length <= 32 && VERSION.test(v.app_version)
    && build(v.build_id) && (v.channel === 'release' || v.channel === 'beta' || v.channel === 'dev')
    && typeof v.os_major === 'number' && Number.isInteger(v.os_major) && v.os_major >= 0 && v.os_major <= 999
    && v.device_family === 'windows_pc'
    && (kind !== 'crash' || ((v.category === 'native' || v.category === 'managed' || v.category === 'fatal' || v.category === 'other')
      && typeof v.fingerprint === 'string' && HASH.test(v.fingerprint)))
}

export function emptyQueue(): LaunchQueue { return { v: 1, identity: null, events: [] } }

/** Нет согласия — не восстанавливать ни очередь, ни псевдоним. */
export function parseQueue(raw: string, consent: boolean, now: number): LaunchQueue {
  if (!consent || !raw || raw.length > 200_000) return emptyQueue()
  try {
    const value: unknown = JSON.parse(raw)
    if (!record(value) || value.v !== 1 || !Array.isArray(value.events)) return emptyQueue()
    const ids = new Set<string>()
    const events = value.events.filter((event: unknown): event is LaunchEvent => {
      if (!validEvent(event, now) || ids.has(event.event_id)) return false
      ids.add(event.event_id)
      return true
    }).slice(-MAX_EVENTS)
    const saved = value.identity
    const identity = record(saved) && Object.keys(saved).length === 3 && build(saved.build_id)
      && uuid(saved.installation_id) && typeof saved.created_at === 'number' && Number.isSafeInteger(saved.created_at)
      && saved.created_at <= now && now - saved.created_at < MAX_AGE_MS
      ? { build_id: saved.build_id, installation_id: saved.installation_id, created_at: saved.created_at } : null
    return { v: 1, identity, events }
  } catch { return emptyQueue() }
}

/** Случайный псевдоним живёт не дольше 14 дней и меняется при смене сборки. */
export function identityFor(queue: LaunchQueue, buildId: string, now: number, randomId: () => string): Identity | null {
  if (!build(buildId)) return null
  const old = queue.identity
  if (old && old.build_id === buildId && old.created_at <= now && now - old.created_at < MAX_AGE_MS) return old
  const id = randomId()
  if (!uuid(id)) return null
  return (queue.identity = { build_id: buildId, installation_id: id, created_at: now })
}

export function enqueue(queue: LaunchQueue, event: LaunchEvent, consent: boolean, now: number): boolean {
  if (!consent || !validEvent(event, now) || queue.events.some((e) => e.event_id === event.event_id)) return false
  queue.events = [...queue.events.filter((e) => validEvent(e, now)), event].slice(-MAX_EVENTS)
  return true
}

/** Убираем лишь подтверждённые сервером события, добавленные во время запроса сохраняются. */
export function acknowledge(queue: LaunchQueue, eventIds: readonly string[]): void {
  const ids = new Set(eventIds)
  queue.events = queue.events.filter((event) => !ids.has(event.event_id))
}
