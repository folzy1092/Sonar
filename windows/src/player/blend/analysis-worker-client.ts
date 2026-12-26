import type { BlendAnalysis } from './analysis'
import type { AnalyzeJob, AnalyzeReply } from './analysis.worker'

/** Два файла можно читать параллельно, но FFT занимает один воркер. Передаём каналы
 * только на свободный воркер. Отмена текущей задачи не уничтожает вторую. */
export class WorkerClient {
  private worker: Worker | null = null
  private seq = 0
  private free = Promise.resolve()

  constructor(private readonly create = () => new Worker(new URL('./analysis.worker.ts', import.meta.url), { type: 'module' })) {}

  run(ref: string, channels: Float32Array[], signal: AbortSignal): Promise<BlendAnalysis> {
    const result = this.free.then(() => this.analyze(ref, channels, signal))
    this.free = result.then(() => {}, () => {})
    return result
  }

  private analyze(ref: string, channels: Float32Array[], signal: AbortSignal): Promise<BlendAnalysis> {
    signal.throwIfAborted()
    const worker = this.worker ??= this.create()
    const id = ++this.seq
    return new Promise((ok, fail) => {
      const cleanup = () => {
        worker.onmessage = worker.onerror = worker.onmessageerror = null
        signal.removeEventListener('abort', cancel)
      }
      const stop = (reason: unknown) => {
        cleanup()
        worker.terminate()
        this.worker = null
        fail(reason)
      }
      const cancel = () => stop(signal.reason)
      signal.addEventListener('abort', cancel, { once: true })
      worker.onmessage = (e: MessageEvent<AnalyzeReply>) => {
        if (e.data.id !== id) return
        cleanup()
        if ('result' in e.data) ok(e.data.result)
        else fail(new Error(e.data.error))
      }
      worker.onerror = e => stop(new Error(e.message || 'Ошибка анализа'))
      worker.onmessageerror = () => stop(new Error('Ошибка чтения карты трека'))
      try {
        const job: AnalyzeJob = { id, ref, channels }
        worker.postMessage(job, channels.map(c => c.buffer as ArrayBuffer))
      } catch (e) {
        stop(e)
      }
    })
  }
}
