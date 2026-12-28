// Сессия MSE целиком на фейках: MediaSource / SourceBuffer без браузера, аудио-сервер — fetch,
// который отдаёт файл кусками (короткий 206), как `serve_cached` в stream.rs.
import { getEventListeners } from 'node:events'
import { readFileSync } from 'node:fs'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { decodedHeader, mountFile, recoverMse, playEl, releaseMse } from './mse-stream'
import { applyOutputVolume } from '../output-volume'

const file = new Uint8Array(readFileSync(new URL('./fixtures/tone.flac', import.meta.url)))
/** столько байт аудио-сервер отдаёт за один ответ (заголовок файла — 8286 байт, он целиком в первом) */
const SERVE_LIMIT = 9000
const PIECE = 1024
const FLAC_HEADER_BYTES = 8286

const empty = { length: 0, start: () => 0, end: () => 0 }

class FakeSourceBuffer extends EventTarget {
  updating = false
  mode = 'segments'
  timestampOffset = 0
  buffered = empty
  appended = 0
  appendBuffer(bytes: Uint8Array) {
    this.appended += bytes.length
    this.updating = true
    setTimeout(() => {
      this.updating = false
      this.dispatchEvent(new Event('updateend'))
    })
  }
  remove() {}
  abort() {}
}

class FakeMediaSource extends EventTarget {
  static isTypeSupported = () => true
  static last: FakeMediaSource
  readyState = 'closed'
  duration = NaN
  ended = 0
  sb = new FakeSourceBuffer()
  constructor() {
    super()
    FakeMediaSource.last = this
    setTimeout(() => {
      this.readyState = 'open'
      this.dispatchEvent(new Event('sourceopen'))
    })
  }
  addSourceBuffer() {
    return this.sb
  }
  endOfStream() {
    this.ended++
    this.readyState = 'ended'
  }
}

class FakeAudio extends EventTarget {
  src = ''
  currentTime = 0
  paused = true
}

/** Ответ сервера с `from`: не больше SERVE_LIMIT байт; `cut` — оборвать чтение после стольких байт. */
function serve(from: number, cut?: number): Response {
  const to = Math.min(file.length, from + SERVE_LIMIT)
  let at = from
  const body = new ReadableStream<Uint8Array>({
    pull(c) {
      if (cut !== undefined && at - from >= cut) return c.error(new TypeError('сеть оборвалась'))
      if (at >= to) return c.close()
      const next = Math.min(to, at + PIECE)
      c.enqueue(file.slice(at, next))
      at = next
    },
  })
  const headers = { 'content-range': `bytes ${from}-${to - 1}/${file.length}`, 'content-length': String(to - from) }
  return new Response(body, { status: 206, headers })
}

const rangeOf = (init?: RequestInit) => Number(/bytes=(\d+)-/.exec(new Headers(init?.headers).get('range') ?? '')![1])

let starts: number[] = []

beforeEach(() => {
  starts = []
  vi.stubGlobal('MediaSource', FakeMediaSource)
  vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:fake')
  vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => {})
})

afterEach(() => {
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
})

function stubServer(respond: (from: number, call: number) => Response) {
  vi.stubGlobal(
    'fetch',
    vi.fn(async (_url: string, init?: RequestInit) => {
      const from = rangeOf(init)
      starts.push(from)
      return respond(from, starts.length)
    }),
  )
}

describe('MSE-поток', () => {
  it('короткий 206 — дочитывает с того же байта до конца файла', async () => {
    stubServer((from) => serve(from))
    const el = new FakeAudio()
    await mountFile(el as unknown as HTMLAudioElement, 'http://127.0.0.1/a.flac', 'FLAC', 0, true)
    const ms = FakeMediaSource.last
    await vi.waitFor(() => expect(ms.ended).toBe(1))

    const expected = Array.from({ length: Math.ceil(file.length / SERVE_LIMIT) }, (_, i) => i * SERVE_LIMIT)
    expect(starts).toEqual(expected)
    expect(el.src).toBe('blob:fake')
    // все кадры дошли до SourceBuffer: звука в файле — всё после заголовка
    expect(ms.sb.appended).toBeGreaterThan(file.length - FLAC_HEADER_BYTES)
  })

  it('обрыв посреди ответа — переподключение с позиции, без отката на ссылку', async () => {
    // Первый контроллер действует всю сессию. Через него видны забытые ожидания старых попыток.
    const signals: AbortSignal[] = []
    vi.stubGlobal('AbortController', class extends AbortController {
      constructor() { super(); signals.push(this.signal) }
    })
    stubServer((from, call) => serve(from, call === 2 ? PIECE : undefined))
    const el = new FakeAudio()
    await mountFile(el as unknown as HTMLAudioElement, 'http://127.0.0.1/b.flac', 'FLAC', 0, true)
    const ms = FakeMediaSource.last
    await vi.waitFor(() => expect(ms.ended).toBe(1), { timeout: 3000 })

    // второй ответ оборвался после одного куска — третий запрос с байта, где оборвалось
    expect(starts.slice(0, 3)).toEqual([0, SERVE_LIMIT, SERVE_LIMIT + PIECE])
    expect(el.src).toBe('blob:fake')
    // В норме остаются остановка первого чтения и закрытие сессии, таймер уже завершился.
    expect(getEventListeners(signals[0], 'abort')).toHaveLength(2)
    releaseMse(el as unknown as HTMLAudioElement)
    expect(getEventListeners(signals[0], 'abort')).toHaveLength(0)
  })

  it('закрытие потока во время ожидания исключает повторный запрос', async () => {
    vi.useFakeTimers()
    try {
      stubServer((from, call) => serve(from, call === 2 ? PIECE : undefined))
      const el = new FakeAudio() as unknown as HTMLAudioElement
      const mounting = mountFile(el, 'http://127.0.0.1/stop.flac', 'FLAC', 0, true)
      await vi.advanceTimersByTimeAsync(100)
      await mounting
      // Первый 206 целиком поместился в заголовок. Задержка нужна только после обрыва второго.
      expect(starts).toEqual([0, SERVE_LIMIT])
      expect(vi.getTimerCount()).toBe(1)
      releaseMse(el)
      expect(vi.getTimerCount()).toBe(0)
      await vi.advanceTimersByTimeAsync(3000)
      expect(starts).toEqual([0, SERVE_LIMIT])
      expect(decodedHeader(el)).toBeNull()
    } finally {
      vi.useRealTimers()
    }
  })

  it('сервер упорно отдаёт пустое — откат на прямую ссылку', async () => {
    stubServer((from, call) => (call === 1 ? serve(from) : serve(from, 0)))
    const el = new FakeAudio()
    const url = 'http://127.0.0.1/c.flac'
    await mountFile(el as unknown as HTMLAudioElement, url, 'FLAC', 0, true)
    await vi.waitFor(() => expect(el.src).toBe(url), { timeout: 6000 })

    expect(FakeMediaSource.last.ended).toBe(0)
    // первый ответ + переподключения, все с одного и того же байта
    expect(new Set(starts.slice(1))).toEqual(new Set([SERVE_LIMIT]))
  }, 10_000)
})

it('на Mac при откате MSE на файл регулятор остаётся только на общем выходе', async () => {
  stubServer(from => serve(from))
  const media = new FakeAudio() as unknown as HTMLAudioElement
  const gain = { value: 0, cancelScheduledValues: vi.fn(), setValueAtTime: vi.fn() }
  const master = { context: { currentTime: 0, state: 'suspended' }, gain } as unknown as GainNode
  applyOutputVolume(master, [media], 0.36)
  await mountFile(media, 'http://127.0.0.1/volume.flac', 'FLAC', 0, true)
  expect(media.volume).toBe(0.36)
  applyOutputVolume(master, [media], 0)
  expect(media.volume).toBe(0)
  expect(recoverMse(media)).toBe(true)
  expect(media.volume).toBe(1)
  applyOutputVolume(master, [media], 0.25)
  expect(media.volume).toBe(1)
  expect(gain.setValueAtTime).toHaveBeenLastCalledWith(0.25, 0)
})

it.each([false, true])('при откате MSE повторяет прерванный play только для актуальной команды: %s', async active => {
  stubServer(from => serve(from))
  const a = Object.assign(new FakeAudio(), { play: vi.fn<() => Promise<void>>() })
  const media = a as unknown as HTMLAudioElement
  const url = `http://127.0.0.1/transport-${active}.flac`
  await mountFile(media, url, 'FLAC', 0, true)
  expect(decodedHeader(media)).toEqual({ container: 'FLAC', sampleRate: 8000 })
  let reject!: (e: Error) => void
  a.play.mockImplementationOnce(() => new Promise<void>((_, fail) => { reject = fail })).mockResolvedValue(undefined)
  const playing = playEl(media, () => active)
  expect(recoverMse(media)).toBe(true)
  expect(decodedHeader(media)).toBeNull()
  expect(a.src).toBe(url)
  reject(new DOMException('source changed', 'AbortError'))
  if (active) await playing
  else await expect(playing).rejects.toMatchObject({ name: 'AbortError' })
  expect(a.play).toHaveBeenCalledTimes(active ? 2 : 1)
})
