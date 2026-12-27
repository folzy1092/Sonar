// Анализ сведения в приложении (docs/BLEND.md §4): файл трека — с локального аудио-сервера (`blend_source`),
// декодирование в 11 025 Гц — `OfflineAudioContext`, расчёт — воркер, хранение — `blend_analysis` в базе.
// Пока сведение включено, в очередь идут играющий трек и следующий (§4.5).

import { untrack } from 'svelte'
import { withAudioFile } from './file-use.svelte'
import { api, onOfflineChanged } from '../../lib/api'
import { isTauri } from '../../lib/tauri'
import { player } from '../player.svelte'
import type { BlendAnalysis } from './analysis'
import { decodeAnalysis, validAnalysis } from './analysis-cache'
import { onLibraryScopeChange } from '../../lib/library-scope'
import { AnalyzeQueue, type AnalyzePriority } from './analyze-queue'
import { WorkerClient } from './analysis-worker-client'
import { SAMPLE_RATE } from './features'

/** `ready` — есть, `pending` — считается, `failed` — не вышло (будет обычный кроссфейд), `none` — не просили. */
export type AnalysisState = 'ready' | 'pending' | 'failed' | 'none'

/** Проба принимает только локальный файл или копию с отдельного маршрута. Запрос не может стать сетевым при очистке кэша. */
const MAX_BYTES = 48 * 1024 * 1024

export async function localBytes(ref: string, src: { url: string; temp: boolean }, signal: AbortSignal) {
  signal.throwIfAborted()
  const url = new URL(src.url)
  const path = ref.startsWith('local:') ? '/file' : '/preview'
  if (src.temp || url.protocol !== 'http:' || url.hostname !== '127.0.0.1' ||
    url.pathname !== path || url.searchParams.getAll('ref').length !== 1 || url.searchParams.get('ref') !== ref)
    throw new Error('Нет локальной записи')
  const res = await fetch(url, { redirect: 'error', credentials: 'omit', cache: 'no-store', signal })
  const length = Number(res.headers.get('Content-Length'))
  if (!res.ok || !(length > 0 && length <= MAX_BYTES)) {
    await res.body?.cancel()
    throw new Error('Недоступный размер записи')
  }
  const bytes = await res.arrayBuffer()
  signal.throwIfAborted()
  if (bytes.byteLength !== length) throw new Error('Файл прочитан не полностью')
  return bytes
}

export async function decodeLocal(ref: string, src: { url: string; temp: boolean }, signal: AbortSignal, rate: number) {
  const bytes = await localBytes(ref, src, signal)
  const buffer = await new OfflineAudioContext(2, 1, rate).decodeAudioData(bytes)
  signal.throwIfAborted()
  if (buffer.numberOfChannels > 2 || buffer.length > 600 * rate || buffer.length === 0)
    throw new Error('Недоступная длина или число каналов')
  return buffer
}

/** PCM трека 11 025 Гц, по каналу на массив. */
async function decode(url: string, signal: AbortSignal): Promise<Float32Array[]> {
  signal.throwIfAborted()
  const res = await fetch(url, { signal, redirect: 'error', credentials: 'omit', cache: 'no-store' })
  if (!res.ok) throw new Error(`файл трека: HTTP ${res.status}`)
  const buf = await res.arrayBuffer()
  signal.throwIfAborted()
  const audio = await new OfflineAudioContext(1, 1, SAMPLE_RATE).decodeAudioData(buf)
  return Array.from({ length: audio.numberOfChannels }, (_, c) => audio.getChannelData(c))
}

async function load(refs: string[]): Promise<Record<string, BlendAnalysis>> {
  const rows = await api.blendGet(refs)
  const out: Record<string, BlendAnalysis> = {}
  for (const [ref, row] of Object.entries(rows)) {
    const a = decodeAnalysis(ref, row.version, row.data)
    if (a) out[ref] = a
  }
  return out
}

class BlendAnalysisStore {
  /** Растёт на каждое изменение очереди: экраны читают `state` / `peek` реактивно. */
  private tick = $state(0)
  private readonly worker = new WorkerClient()
  private readonly queue = new AnalyzeQueue(
    {
      load,
      compute: (ref, signal) => withAudioFile(ref, () => this.compute(ref, signal)),
      save: (a) => api.blendPut(a.ref, a.version, JSON.stringify(a)),
    },
    () => this.tick++,
  )
  private started = false

  init() {
    if (this.started || !isTauri) return
    this.started = true
    onLibraryScopeChange((changed) => {
      if (changed) this.reset()
    })
    player.blendAnalysisOf = (ref) => this.peek(ref) ?? null
    // сеть вернулась — треки, которые не скачались, можно пробовать снова
    onOfflineChanged((on) => {
      if (!on) this.queue.forgetFailures()
    })
    $effect.root(() => {
      $effect(() => {
        if (!player.blendOn) {
          untrack(() => this.queue.follow())
          return
        }
        const now = player.current?.ref
        const next = player.repeat === 'one' ? undefined : player.upNext[0]?.ref
        untrack(() => this.queue.follow(now, next))
      })
    })
  }

  peek(ref: string): BlendAnalysis | undefined {
    void this.tick
    return this.queue.peek(ref)
  }

  state(ref: string): AnalysisState {
    void this.tick
    if (this.queue.peek(ref)) return 'ready'
    if (this.queue.pending(ref)) return 'pending'
    return this.queue.failure(ref) ? 'failed' : 'none'
  }

  /** Счётчики очереди для отладочной карточки. */
  stats() {
    void this.tick
    return this.queue.stats()
  }

  failure(ref: string): string | undefined {
    void this.tick
    return this.queue.failure(ref)
  }

  request(ref: string, priority: AnalyzePriority = 'now'): Promise<BlendAnalysis | null> {
    return this.queue.request(ref, priority)
  }

  /** Снять ждущие фоновые анализы этих треков (закрыли сет-билдер). */
  cancel(refs: Iterable<string>) {
    this.queue.cancel(refs)
  }

  /** Поиск читает только готовые результаты. Не запускает декодирование или скачивание. */
  async cachedOnly(refs: string[], signal: AbortSignal) {
    for (let from = 0; from < refs.length && !signal.aborted; from += 100) {
      await this.queue.warm(refs.slice(from, from + 100))
    }
  }

  /** Сет: поднять готовое из базы, остальное — в хвост очереди. */
  async party(refs: string[], current: (ref: string) => boolean): Promise<void> {
    await this.queue.warm(refs)
    for (const ref of refs) if (current(ref)) void this.queue.request(ref, 'party')
  }

  /** «Очистить» в Хранилище: база уже пустая — память тоже. */
  reset() {
    this.queue.reset()
  }

  private async compute(ref: string, signal: AbortSignal): Promise<BlendAnalysis> {
    signal.throwIfAborted()
    const ticket = crypto.randomUUID()
    const cancel = () => void api.blendCancel(ticket).catch(() => {})
    signal.addEventListener('abort', cancel, { once: true })
    const src = await api.blendSource(ref, ticket).finally(() => signal.removeEventListener('abort', cancel))
    try {
      const a = await this.worker.run(ref, await decode(src.url, signal), signal)
      if (!validAnalysis(a, ref, a.version)) throw new Error('Неполная карта трека')
      return a
    } finally {
      if (src.temp) await api.blendRelease(ref).catch(() => {})
    }
  }
}

export const blendAnalysis = new BlendAnalysisStore()
