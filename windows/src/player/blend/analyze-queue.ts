// Очередь анализа сведения (docs/BLEND.md §4.1, §4.5): не больше двух треков одновременно, текущий и
// следующий — раньше пула сета, один трек не считается дважды. Сначала смотрим в базу (готовый анализ
// той же версии), нет — считаем и сохраняем. Не вышло — помним причину до `forgetFailures` (сеть
// вернулась, кэш почистили), чтобы не долбить один и тот же трек на каждом переключении.
// Чистая логика: загрузка, расчёт и сохранение приходят снаружи (`analyze.svelte.ts`, тесты).

import { ANALYSIS_VERSION, type BlendAnalysis } from './analysis'

export const ANALYZE_CONCURRENCY = 2

/** `now` — играет или следующий, `party` — пул «Свести в сет». */
export type AnalyzePriority = 'now' | 'party'

export interface AnalyzeDeps {
  /** Готовые анализы из базы — любой версии, отбор здесь. */
  load(refs: string[]): Promise<Record<string, BlendAnalysis>>
  /** Скачать, декодировать и посчитать. */
  compute(ref: string, signal: AbortSignal): Promise<BlendAnalysis>
  save(a: BlendAnalysis): Promise<void>
}

interface Job {
  generation: number
  abort: AbortController
  pinned: boolean
  ref: string
  priority: AnalyzePriority
  promise: Promise<BlendAnalysis | null>
  resolve: (a: BlendAnalysis | null) => void
}

const compatible = (a: BlendAnalysis | undefined, ref: string): a is BlendAnalysis =>
  a?.ref === ref && (a.version === 1 || a.version === 2 || a.version === ANALYSIS_VERSION)

export class AnalyzeQueue {
  private readonly ready = new Map<string, BlendAnalysis>()
  private readonly failed = new Map<string, string>()
  private readonly waiting: Job[] = []
  private readonly running = new Set<Job>()
  /** Растёт на `reset`: задачи старого поколения результат не записывают. */
  private generation = 0
  /** Сколько треков посчитано (декодировано) за сессию — для отладки. */
  private computed = 0

  constructor(
    private readonly deps: AnalyzeDeps,
    private readonly onChange: () => void = () => {},
    private readonly concurrency = ANALYZE_CONCURRENCY,
  ) {}

  /** Готовый анализ из памяти, без ожидания. */
  peek(ref: string): BlendAnalysis | undefined {
    return this.ready.get(ref)
  }

  /** Почему анализа нет (или `undefined`, если не падал). */
  failure(ref: string): string | undefined {
    return this.failed.get(ref)
  }

  /** Для отладки (§10.3): анализов в памяти, ждут, идут, упали, посчитано за сессию. */
  stats(): { ready: number; waiting: number; running: number; failed: number; computed: number } {
    return { ready: this.ready.size, waiting: this.waiting.length, running: this.running.size, failed: this.failed.size, computed: this.computed }
  }

  private active(ref: string) {
    for (const job of this.running) if (job.ref === ref && !job.abort.signal.aborted && job.generation === this.generation) return job
  }

  pending(ref: string): boolean {
    return !!this.active(ref) || this.waiting.some((j) => j.ref === ref)
  }

  /** Анализ трека: из памяти, базы или посчитать. `null` — не вышло (причина — `failure`). */
  request(ref: string, priority: AnalyzePriority = 'now'): Promise<BlendAnalysis | null> {
    return this.enqueue(ref, priority, true)
  }

  /** При быстром листании отменяем только автоматические запросы без других слушателей. */
  follow(now?: string, next?: string): void {
    const wanted = new Set([now, next])
    for (const job of this.running) {
      if (!job.pinned && !wanted.has(job.ref)) job.abort.abort()
    }
    for (let i = this.waiting.length - 1; i >= 0; i--) {
      const job = this.waiting[i]
      if (job.pinned || wanted.has(job.ref)) continue
      this.waiting.splice(i, 1)
      job.resolve(null)
    }
    for (const ref of wanted) if (ref) void this.enqueue(ref, 'now', false)
  }

  private enqueue(ref: string, priority: AnalyzePriority, pinned: boolean): Promise<BlendAnalysis | null> {
    const hit = this.ready.get(ref)
    if (hit?.version === ANALYSIS_VERSION) return Promise.resolve(hit)
    if (this.failed.has(ref)) return Promise.resolve(hit ?? null)
    const live = this.active(ref)
    if (live) {
      live.pinned ||= pinned
      if (priority === 'now') live.priority = 'now'
      return live.promise
    }
    const queued = this.waiting.find((j) => j.ref === ref)
    if (queued) {
      queued.pinned ||= pinned
      if (priority === 'now' && queued.priority === 'party') this.promote(queued)
      return queued.promise
    }
    let resolve!: Job['resolve']
    const promise = new Promise<BlendAnalysis | null>((r) => (resolve = r))
    const job: Job = { ref, priority, promise, resolve, generation: this.generation, pinned, abort: new AbortController() }
    if (priority === 'now') this.waiting.splice(this.firstParty(), 0, job)
    else this.waiting.push(job)
    this.pump()
    return promise
  }

  /** Поднять в память всё, что уже есть в базе (сет: план без ожидания каждого трека). */
  async warm(refs: string[]): Promise<void> {
    const missing = refs.filter((r) => !this.ready.has(r))
    if (missing.length === 0) return
    const gen = this.generation
    const rows = await this.deps.load(missing)
    if (gen !== this.generation) return
    let changed = false
    for (const ref of missing) {
      const a = rows[ref]
      if (!compatible(a, ref) || this.ready.has(ref)) continue
      this.ready.set(ref, a)
      changed = true
    }
    if (changed) this.onChange()
  }

  /** Сеть вернулась или файл появился — упавшие треки можно пробовать снова. */
  forgetFailures(): void {
    if (this.failed.size === 0) return
    this.failed.clear()
    this.onChange()
  }

  /** Снять ещё не начатые задачи «в фоне» (`party`) по этим трекам — закрыли сет-билдер: не качать 2000 треков зря.
   *  Идущие доработают; поднятые до `now` (играет / следующий) остаются. Снятые получают `null`. */
  cancel(refs: Iterable<string>): void {
    const drop = new Set(refs)
    for (let i = this.waiting.length - 1; i >= 0; i--) {
      const job = this.waiting[i]
      if (job.priority !== 'party' || !drop.has(job.ref)) continue
      this.waiting.splice(i, 1)
      job.resolve(null)
    }
  }

  /** Хранилище очищено: память тоже. Идущие задачи доработают, но ничего не запишут. */
  reset(): void {
    this.generation++
    for (const job of this.running) job.abort.abort()
    this.ready.clear()
    this.failed.clear()
    for (const job of this.waiting.splice(0)) job.resolve(null)
    this.onChange()
  }

  private firstParty(): number {
    const i = this.waiting.findIndex((j) => j.priority === 'party')
    return i < 0 ? this.waiting.length : i
  }

  private promote(job: Job): void {
    this.waiting.splice(this.waiting.indexOf(job), 1)
    job.priority = 'now'
    this.waiting.splice(this.firstParty(), 0, job)
  }

  private pump(): void {
    while (this.running.size < this.concurrency && this.waiting.length > 0) {
      // До удаления временного файла прежней задачей этот ref занят, даже после abort.
      const occupied = new Set(Array.from(this.running, job => job.ref))
      const index = this.waiting.findIndex(j => !occupied.has(j.ref))
      if (index < 0) break
      const [job] = this.waiting.splice(index, 1)
      this.running.add(job)
      void this.run(job)
    }
  }

  private async run(job: Job): Promise<void> {
    const gen = this.generation
    let result: BlendAnalysis | null = null
    let error = 'unknown'
    try {
      result = await this.obtain(job.ref, gen, job.abort.signal)
    } catch (err) {
      error = err instanceof Error ? err.message : String(err)
    }
    this.running.delete(job)
    const current = gen === this.generation && !job.abort.signal.aborted
    if (current && result) this.ready.set(job.ref, result)
    else if (current) this.failed.set(job.ref, error)
    job.resolve(current ? result ?? this.ready.get(job.ref) ?? null : null)
    this.onChange()
    this.pump()
  }

  private async obtain(ref: string, gen: number, signal: AbortSignal): Promise<BlendAnalysis> {
    const stored = this.ready.get(ref) ?? (await this.deps.load([ref]))[ref]
    signal.throwIfAborted()
    if (gen !== this.generation) throw new Error('Анализ отменён')
    if (compatible(stored, ref)) {
      if (stored.version === ANALYSIS_VERSION) return stored
      // Пока новая карта считается, старый план работает даже в офлайне.
      if (!this.ready.has(ref)) {
        this.ready.set(ref, stored)
        this.onChange()
      }
    }
    const a = await this.deps.compute(ref, signal)
    signal.throwIfAborted()
    if (a.ref !== ref || a.version !== ANALYSIS_VERSION) throw new Error('Неизвестная карта трека')
    this.computed++
    if (gen === this.generation) await this.deps.save(a)
    return a
  }
}
