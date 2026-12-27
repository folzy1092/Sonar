/** Значения до оформления. Соседние отсчёты и каналы объединяем по максимуму модуля. */
export function foldPeaks(source: Float32Array, requested: number): Float32Array {
  const count = Math.min(source.length, Math.floor(requested))
  if (!Number.isFinite(count) || count < 1) return new Float32Array()
  const output = new Float32Array(count)
  let pos = 0
  for (let i = 0; i < count; i++) {
    let peak = 0
    const end = Math.floor((i + 1) * source.length / count)
    while (pos < end) {
      const value = Math.abs(source[pos++])
      if (value > peak && Number.isFinite(value)) peak = value
    }
    output[i] = Math.min(1, peak)
  }
  return output
}

export async function audioPeaks(audio: AudioBuffer, signal: AbortSignal): Promise<Float32Array> {
  const count = Math.min(4096, audio.length)
  const peaks = new Float32Array(count)
  for (let c = 0; c < audio.numberOfChannels; c++) {
    const samples = audio.getChannelData(c)
    for (let i = 0; i < count; i += 64) {
      signal.throwIfAborted()
      const end = Math.min(i + 64, count)
      const block = samples.subarray(Math.floor(i * audio.length / count), Math.floor(end * audio.length / count))
      const values = foldPeaks(block, end - i)
      for (let j = 0; j < values.length; j++) peaks[i+j] = Math.max(peaks[i+j], values[j])
      if (audio.length > 1_000_000 && end % 256 === 0) await new Promise(resolve => setTimeout(resolve, 0))
    }
  }
  signal.throwIfAborted()
  return peaks
}

/** Одна задача на запись для нескольких ползунков. Декодер не прерывается посередине,
 * поэтому следующий запрос ждёт освобождения предыдущего буфера. */
export class WaveformCache {
  private readonly ready = new Map<string, Float32Array>()
  private readonly tasks = new Map<string, { ctrl: AbortController; readers: number; result: Promise<Float32Array> }>()
  private tail = Promise.resolve()

  constructor(private readonly load: (ref: string, signal: AbortSignal) => Promise<Float32Array>, private capacity = 32) {}

  clear() {
    this.ready.clear()
    for (const job of this.tasks.values()) job.ctrl.abort()
    this.tasks.clear()
  }

  watch(ref: string, receive: (peaks: Float32Array) => void): () => void {
    const hit = this.ready.get(ref)
    if (hit) {
      this.ready.delete(ref)
      this.ready.set(ref, hit)
      receive(hit)
      return () => {}
    }
    let job = this.tasks.get(ref)
    if (!job) {
      const ctrl = new AbortController()
      const result = this.tail.then(async () => {
        ctrl.signal.throwIfAborted()
        const values = await this.load(ref, ctrl.signal)
        ctrl.signal.throwIfAborted()
        if (this.ready.size >= this.capacity) this.ready.delete(this.ready.keys().next().value!)
        this.ready.set(ref, values)
        return values
      }).finally(() => {
        if (this.tasks.get(ref)?.ctrl === ctrl) this.tasks.delete(ref)
      })
      this.tail = result.then(() => {}, () => {})
      job = { ctrl, readers: 0, result }
      this.tasks.set(ref, job)
    }
    const active = job
    active.readers++
    let open = true
    void active.result.then(values => {
      if (open && !active.ctrl.signal.aborted) receive(values)
    }, () => {})
    return () => {
      if (!open) return
      open = false
      if (--active.readers === 0 && this.tasks.get(ref) === active) {
        this.tasks.delete(ref)
        active.ctrl.abort()
      }
    }
  }
}
