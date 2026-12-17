// Служба очереди статистики. Сетевой мост и получение подтверждённого исхода предоставляет платформа.
import { acknowledge, emptyQueue, enqueue, identityFor, parseQueue, validEvent, type CrashCategory, type LaunchEvent, type LaunchQueue } from './reliability'

export type LaunchMetadata = Pick<LaunchEvent, 'app_version' | 'build_id' | 'channel' | 'os_major'>
export type ConfirmedOutcome = ({ kind: 'clean' } | { kind: 'crash'; category: CrashCategory; fingerprint: string }) & { observation_id: string; occurred_at: number }
export type ReliabilityDriver = {
  now(): number
  uuid(): string
  consent(): boolean
  online(): boolean
  save(value: string): Promise<void>
  send(body: { v: 1; events: LaunchEvent[] }): Promise<'sent' | 'rejected'>
}

/** Один сериализованный снимок содержит очередь и активное наблюдение. */
export class ReliabilityService {
  private queue: LaunchQueue = emptyQueue()
  private active: LaunchEvent | null = null
  private writes: Promise<void> = Promise.resolve()
  private generation = 0
  private sending = false

  constructor(private readonly driver: ReliabilityDriver) {}

  /** Снимок ещё до начала нового запуска. Без подтверждённого маркера старый исход остаётся неизвестным. */
  async start(raw: string, metadata: LaunchMetadata, previous: ConfirmedOutcome | null): Promise<void> {
    if (!this.driver.consent()) return this.clear()
    let saved: unknown
    try { saved = JSON.parse(raw) } catch { saved = null }
    const object = saved && typeof saved === 'object' && !Array.isArray(saved) ? saved as Record<string, unknown> : {}
    this.queue = parseQueue(JSON.stringify(object.queue ?? null), true, this.driver.now())
    const old = object.active
    this.active = validEvent(old, this.driver.now()) && old.kind === 'start' ? old : null
    if (previous && this.active) this.finish(previous)
    this.active = null
    const identity = identityFor(this.queue, metadata.build_id, this.driver.now(), () => this.driver.uuid())
    if (identity) {
      const startedAt = this.driver.now()
      const event: LaunchEvent = {
        event_id: this.driver.uuid(), observation_id: this.driver.uuid(), installation_id: identity.installation_id,
        kind: 'start', occurred_at: startedAt, observation_started_at: startedAt, platform: 'windows', device_family: 'windows_pc', ...metadata,
      }
      if (enqueue(this.queue, event, true, this.driver.now())) this.active = event
    }
    await this.persist()
  }

  /** Использовать только при подтверждённом исходе. При обычном исчезновении процесса исход неизвестен. */
  async complete(outcome: ConfirmedOutcome): Promise<void> {
    if (!this.driver.consent()) return this.clear()
    if (this.finish(outcome)) await this.persist()
  }

  private finish(outcome: ConfirmedOutcome): boolean {
    if (!this.active || outcome.observation_id !== this.active.observation_id
      || !Number.isSafeInteger(outcome.occurred_at) || outcome.occurred_at < this.active.occurred_at
      || outcome.occurred_at > this.driver.now() || this.driver.now() - this.active.occurred_at > 7 * 86400_000
      || outcome.occurred_at - this.active.occurred_at > 7 * 86400_000) return false
    const event: LaunchEvent = { ...this.active, event_id: this.driver.uuid(), ...outcome }
    if (!enqueue(this.queue, event, true, this.driver.now())) return false
    this.active = null
    return true
  }

  /** Последовательные записи не дадут старому снимку перезаписать удаление после отзыва согласия. */
  private persist(): Promise<void> {
    const snapshot = JSON.stringify({ queue: this.queue, active: this.active })
    const write = this.writes.catch(() => {}).then(() => this.driver.save(snapshot))
    this.writes = write
    return write
  }

  async clear(): Promise<void> {
    this.generation++
    this.queue = emptyQueue()
    this.active = null
    const write = this.writes.catch(() => {}).then(() => this.driver.save(''))
    this.writes = write
    await write
  }

  /** Только после записи на диск; при сети/429 данные остаются до следующей попытки. */
  async flush(): Promise<void> {
    if (this.sending || !this.driver.consent() || !this.driver.online()) return
    this.sending = true
    const generation = this.generation
    try {
      await this.writes
      if (!this.driver.consent() || !this.driver.online() || generation !== this.generation) return
      this.queue = parseQueue(JSON.stringify(this.queue), true, this.driver.now())
      const events = this.queue.events.slice(0, 25)
      if (!events.length) return
      // Сервер обрабатывает пачку атомарно. Постоянный отказ делим до одиночного
      // события, чтобы одна неверная запись не блокировала остальные. Повторы безопасны.
      const sendPart = async (part: LaunchEvent[]): Promise<void> => {
        if (!this.driver.consent() || !this.driver.online() || generation !== this.generation) return
        const result = await this.driver.send({ v: 1, events: part })
        if (!this.driver.consent() || generation !== this.generation) return
        if (result === 'rejected' && part.length > 1) {
          const mid = Math.floor(part.length / 2)
          await sendPart(part.slice(0, mid))
          await sendPart(part.slice(mid))
          return
        }
        acknowledge(this.queue, part.map((e) => e.event_id))
        await this.persist()
      }
      await sendPart(events)
    } finally { this.sending = false }
  }
}
