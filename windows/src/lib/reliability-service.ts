// Служба очереди статистики запусков. Сетевой мост, маркер прошлого запуска и записи на диск даёт платформа.
import {
  acknowledge, batchBody, emptyQueue, enqueue, openObservation, outcomeEvent, parseQueue, pruneEvents, startEvent, takeBatch,
  type LaunchEvent, type LaunchQueue, type MarkerOutcome, type StartMetadata,
} from './reliability'

export type LaunchMetadata = StartMetadata
/** Маркер прошлого запуска (`reliability_previous`); `outcome: null` — исход неизвестен. */
export type PreviousLaunch = { observation_id: string; started_at: number; outcome: MarkerOutcome | null }
/** `sent` — сервер ответил 200 (принятые и `rejected` одинаково не нужны очереди); `rejected` — вся пачка не по контракту. */
export type SendResult = { status: 'sent'; rejected: string[] } | { status: 'rejected' }
export type ReliabilityDriver = {
  now(): number
  uuid(): string
  consent(): boolean
  /** Можно ли сейчас слать: вошли в аккаунт и нет офлайн-режима. */
  online(): boolean
  save(value: string): Promise<void>
  /** Бросает при 429, 5xx, сети, `consent_required`: события остаются в очереди. */
  send(body: { v: 2; events: LaunchEvent[] }): Promise<SendResult>
  /** Записать маркер нового наблюдения (`reliability_begin`). */
  begin(observationId: string, startedAt: number): Promise<void>
}

/** За один проход отправки; лимит аккаунта на сервере — 60 запросов в час, очередь вмещает 100 событий. */
const MAX_BATCHES_PER_FLUSH = 5

/** Один сериализованный снимок содержит очередь и открытое наблюдение. */
export class ReliabilityService {
  private queue: LaunchQueue = emptyQueue()
  private active: LaunchEvent | null = null
  private writes: Promise<void> = Promise.resolve()
  private generation = 0
  private sending = false
  private running = false

  constructor(private readonly driver: ReliabilityDriver) {}

  /**
   * Начало запуска. `metadata === null` (локальная сборка) — ничего не собираем. Порядок: исход прошлого запуска и новый
   * старт кладутся в очередь, снимок сохраняется, и только потом пишется маркер. Если запись маркера не удалась, у нового
   * старта просто не будет исхода; обратный порядок мог бы дать маркер, чей старт в очереди так и не появился.
   */
  async start(raw: string, metadata: LaunchMetadata | null, previous: PreviousLaunch | null): Promise<void> {
    if (!this.driver.consent()) return this.clear()
    if (!metadata) return
    const now = this.driver.now()
    const saved = parseSnapshot(raw)
    this.queue = parseQueue(JSON.stringify(saved.queue), true, now)
    const open = openObservation(saved.active, now) ? saved.active : null
    if (previous?.outcome) this.finishPrevious(previous, previous.outcome, open, now)
    const observationId = this.driver.uuid()
    const event = startEvent(metadata, this.driver.uuid(), observationId, now)
    const next = enqueue(this.queue, event, true, now)
    this.active = next ? event : null
    if (next) this.queue = next
    this.running = true
    await this.persist()
    if (!this.active) return
    try { await this.driver.begin(observationId, now) } catch (e) { console.warn('статистика запусков: маркер не записан', e) }
  }

  /** Старт берём у открытого наблюдения или из очереди; исход не должен появиться без своего старта. */
  private finishPrevious(previous: PreviousLaunch, outcome: MarkerOutcome, open: LaunchEvent | null, now: number): void {
    const start = [open, ...this.queue.events].find((e) => e?.kind === 'start' && e.observation_id === previous.observation_id)
    if (!start || start.observation_started_at !== previous.started_at) return
    if (this.queue.events.some((e) => e.observation_id === start.observation_id && e.kind !== 'start')) return
    const event = outcomeEvent(start, outcome, this.driver.uuid(), now)
    const next = event && enqueue(this.queue, event, true, now)
    if (next) this.queue = next
  }

  /** Последовательные записи не дадут старому снимку перезаписать удаление после отзыва согласия. */
  private persist(): Promise<void> {
    const snapshot = JSON.stringify({ queue: this.queue, active: this.active })
    const write = this.writes.catch(() => {}).then(() => this.driver.save(snapshot))
    this.writes = write
    return write
  }

  /** Согласия нет: очередь и открытое наблюдение стираются сразу. */
  async clear(): Promise<void> {
    this.generation++
    this.running = false
    this.queue = emptyQueue()
    this.active = null
    const write = this.writes.catch(() => {}).then(() => this.driver.save(''))
    this.writes = write
    await write
  }

  /**
   * Отправка очереди пачками. После ответа сервера (`sent` — принятые и отклонённые, `rejected` — вся пачка) события пачки
   * снимаются: повтор ничего бы не изменил. Ошибка драйвера пробрасывается, очередь остаётся до следующей попытки.
   */
  async flush(): Promise<void> {
    if (this.sending || !this.running || !this.driver.consent() || !this.driver.online()) return
    this.sending = true
    const generation = this.generation
    try {
      await this.writes
      for (let i = 0; i < MAX_BATCHES_PER_FLUSH; i++) {
        if (!this.driver.consent() || !this.driver.online() || generation !== this.generation) return
        const now = this.driver.now()
        this.queue = { v: 2, events: pruneEvents(this.queue.events, now) }
        const batch = takeBatch(this.queue.events)
        if (!batch.length) return
        await this.driver.send(batchBody(batch))
        if (!this.driver.consent() || generation !== this.generation) return
        this.queue = acknowledge(this.queue, batch.map((e) => e.event_id))
        await this.persist()
      }
    } finally { this.sending = false }
  }
}

function parseSnapshot(raw: string): { queue: unknown; active: unknown } {
  try {
    const value: unknown = JSON.parse(raw)
    if (value && typeof value === 'object' && !Array.isArray(value)) {
      const { queue, active } = value as Record<string, unknown>
      return { queue: queue ?? null, active: active ?? null }
    }
  } catch { /* повреждённый снимок — начинаем с пустого */ }
  return { queue: null, active: null }
}
