// FLAC и MP3 с локального аудио-сервера — через MediaSource, а не прямой ссылкой: движок держит в памяти
// только окно вокруг позиции (≈20 с позади, 10…60 с впереди), а не весь сыгранный файл, и быстрое
// перещёлкивание не копит буферы. В WKWebView у MSE собственный регулятор громкости.
// Что-то не так (формат, ошибка разбора, сеть кончилась) — тот же
// файл прямой ссылкой с той же позиции, а адрес запоминается и второй раз через MSE не идёт.

import { setDeckOutput } from '../output-volume'
import { concatAll } from './bytes'
import { FlacFramer, MORE, parseFlacHeader, type FlacHeader } from './flac'
import { FLAC_MP4, flacInit, flacSegment } from './fmp4'
import { SeekIndex, type SeekMark } from './index'
import { Mp3Framer, id3Size, mp3Duration, parseMp3Start, xingMarks, type Mp3Start } from './mp3'
import { sniff } from './sniff'
import { aheadFull, aheadSeconds, evictRange, rangesOf, seekPlan } from './window'

/** Качество с аудио-сервера, которое можно пробовать через MSE (остальное — сразу ссылкой). */
const MSE_QUALITY = /^(FLAC|MP3)/i
/** Сколько читать начала файла, чтобы понять формат и разобрать заголовок. */
const SNIFF_LIMIT = 16 << 20
const RECONNECTS = 3
const RECONNECT_PAUSE_MS = 500
/** Адресов, которые MSE не осилил, помним не больше этого. */
const FAILED_LIMIT = 200
/** FLAC после прыжка начинаем чуть раньше цели: место в файле — оценка. */
const FLAC_LEAD_SEC = 3
/** Старт с позиции меньше этой — с начала файла тем же чтением, без прыжка. */
const START_JUMP_SEC = 0.5
/** Не прыгать в самый конец: за последним кадром читать нечего. */
const END_GUARD_SEC = 0.5
/** Битрейт, пока размер или длительность неизвестны, байт/с (≈ FLAC CD). */
const DEFAULT_BYTE_RATE = 110_000
/** Позицию после прыжка двигаем, только если она ушла дальше этого. */
const SNAP_EPSILON_SEC = 0.1

interface Cut {
  bytes: Uint8Array | null
  marks: SeekMark[]
}
type Cutter = (chunk: Uint8Array | null) => Cut

interface Format {
  sampleRate: number
  container: 'FLAC' | 'MP3'
  mime: string
  /** MP3: SourceBuffer сам ставит время подряд, после прыжка время задаёт `timestampOffset` */
  sequence: boolean
  /** с, 0 — неизвестна */
  duration: number
  init: Uint8Array | null
  /** позиция первого кадра со звуком */
  first: number
  marks: SeekMark[]
  lead: number
  cutter(offset: number, time: number): Cutter
}

const NO_CUT: Cut = { bytes: null, marks: [] }

function flacFormat(h: FlacHeader): Format {
  const { info } = h
  let sequence = 1
  return {
    sampleRate: info.sampleRate,
    container: 'FLAC',
    mime: FLAC_MP4,
    sequence: false,
    duration: info.totalSamples ? info.totalSamples / info.sampleRate : 0,
    init: flacInit(info),
    first: h.firstFrame,
    marks: h.seek.map((p) => ({ time: p.sample / info.sampleRate, offset: h.firstFrame + p.offset })),
    lead: FLAC_LEAD_SEC,
    cutter(offset) {
      const framer = new FlacFramer(info, offset)
      return (chunk) => {
        const frames = chunk ? framer.push(chunk) : framer.end()
        if (!frames.length) return NO_CUT
        return {
          bytes: flacSegment(frames, sequence++),
          marks: frames.map((f) => ({ time: f.sample / info.sampleRate, offset: f.offset })),
        }
      }
    },
  }
}

function mp3Format(s: Mp3Start, size: number | null): Format {
  const duration = mp3Duration(s, size)
  return {
    sampleRate: s.head.sampleRate,
    container: 'MP3',
    mime: 'audio/mpeg',
    sequence: true,
    duration,
    init: null,
    first: s.firstAudio,
    marks: xingMarks(s, duration, size),
    lead: 0,
    cutter(offset, time) {
      const framer = new Mp3Framer(s.head, offset, time)
      return (chunk) => {
        const frames = chunk ? framer.push(chunk) : framer.end()
        if (!frames.length) return NO_CUT
        return { bytes: concatAll(frames.map((f) => f.data)), marks: frames.map((f) => ({ time: f.time, offset: f.offset })) }
      }
    },
  }
}

// ——— мелочи ———

const failed = new Set<string>()
/** куда элемент откатился на прямую ссылку — `playEl` повторяет запуск только после такой подмены */
const fallbacks = new WeakMap<HTMLMediaElement, string>()
const lives = new WeakMap<HTMLMediaElement, AbortController>()
const sessions = new WeakMap<HTMLMediaElement, Session>()

function remember(url: string) {
  if (failed.size >= FAILED_LIMIT) failed.delete(failed.values().next().value as string)
  failed.add(url)
}

class Cancelled extends Error {}

/** Событие `type` у `target` или отмена `signal`. */
function until(target: EventTarget, type: string, signal: AbortSignal): Promise<void> {
  return new Promise((resolve, reject) => {
    if (signal.aborted) return reject(new Cancelled())
    const done = () => {
      target.removeEventListener(type, done)
      signal.removeEventListener('abort', stop)
      resolve()
    }
    const stop = () => {
      target.removeEventListener(type, done)
      reject(new Cancelled())
    }
    target.addEventListener(type, done, { once: true })
    signal.addEventListener('abort', stop, { once: true })
  })
}

function pause(ms: number, signal: AbortSignal): Promise<void> {
  return new Promise((resolve, reject) => {
    if (signal.aborted) return reject(new Cancelled())
    const stop = () => {
      clearTimeout(id)
      reject(new Cancelled())
    }
    const id = setTimeout(() => {
      signal.removeEventListener('abort', stop)
      resolve()
    }, ms)
    signal.addEventListener('abort', stop, { once: true })
  })
}

/** Размер файла из `Content-Range: bytes a-b/N` или `Content-Length` ответа 200. */
function fileSize(res: Response): number | null {
  const total = Number(res.headers.get('content-range')?.split('/')[1])
  if (total > 0) return total
  const len = Number(res.headers.get('content-length'))
  return res.status === 200 && len > 0 ? len : null
}

type Reader = ReadableStreamDefaultReader<Uint8Array>

async function open(url: string, offset: number, signal: AbortSignal): Promise<{ res: Response; reader: Reader }> {
  const res = await fetch(url, { headers: { Range: `bytes=${offset}-` }, signal })
  if (!(res.status === 206 || (res.status === 200 && offset === 0)) || !res.body) {
    void res.body?.cancel()
    throw new Error(`mse: HTTP ${res.status}`)
  }
  return { res, reader: res.body.getReader() }
}

interface Probe {
  format: Format
  size: number | null
  head: Uint8Array
  reader: Reader
  ctrl: AbortController
}

/** Начало файла: формат и заголовок. `null` — не FLAC и не MP3 или не разобрался (играем ссылкой). */
async function probe(url: string, life: AbortSignal): Promise<Probe | null> {
  const ctrl = new AbortController()
  life.addEventListener('abort', () => ctrl.abort(), { once: true })
  const { res, reader } = await open(url, 0, ctrl.signal)
  try {
    const found = await readHead(reader, fileSize(res))
    if (!found) ctrl.abort()
    return found && { ...found, reader, ctrl }
  } catch (e) {
    ctrl.abort()
    throw e
  }
}

async function readHead(reader: Reader, size: number | null): Promise<Omit<Probe, 'reader' | 'ctrl'> | null> {
  // куски копим списком и склеиваем раз за чтение, а не каждый кусок с начала заново
  const chunks: Uint8Array[] = []
  let head: Uint8Array = new Uint8Array(0)
  let done = false
  const final = () => done || head.length >= SNIFF_LIMIT
  const more = async () => {
    const r = await reader.read()
    if (r.done) done = true
    else {
      chunks.push(r.value)
      head = chunks.length === 1 ? r.value : concatAll(chunks)
    }
  }
  let kind = sniff(head, false)
  while (kind === MORE) {
    if (final()) return null
    await more()
    kind = sniff(head, final())
  }
  if (kind === 'flac') {
    for (;;) {
      const skip = id3Size(head)
      const h = skip === MORE ? null : parseFlacHeader(head, skip)
      if (h) return { format: flacFormat(h), size, head }
      if (final()) return null
      await more()
    }
  }
  if (kind === 'mp3') {
    for (;;) {
      const s = parseMp3Start(head, final())
      if (s && s !== MORE) return { format: mp3Format(s, size), size, head }
      if (s === null || final()) return null
      await more()
    }
  }
  return null
}

// ——— сессия: один файл в одном <audio> ———

/** Первичный файл до упаковки FLAC в fMP4, только пока эта сессия привязана к деке. */
export function decodedHeader(el: HTMLMediaElement) {
  return sessions.get(el)?.header ?? null
}

class Session {
  get header() {
    if (this.fellBack || this.life.signal.aborted || this.el.src !== this.blobUrl) return null
    return { sampleRate: this.fmt.sampleRate, container: this.fmt.container }
  }

  private gen = 0
  private ctrl: AbortController | null = null
  private wakers: (() => void)[] = []
  private closed = false
  private fetching = false
  /** время кадров точное: метки можно класть в индекс */
  private exact = true
  /** после прыжка: куда поставить позицию, когда придёт первая порция */
  private snapTo: number | null = null
  /** уже ушли на прямую ссылку */
  private fellBack = false
  private readonly sb: SourceBuffer
  private readonly index: SeekIndex
  private readonly ahead: number
  private readonly off: (() => void)[] = []

  constructor(
    private readonly el: HTMLAudioElement,
    private readonly url: string,
    private readonly blobUrl: string,
    private readonly ms: MediaSource,
    private readonly fmt: Format,
    private readonly size: number | null,
    private readonly life: AbortController,
  ) {
    this.sb = ms.addSourceBuffer(fmt.mime)
    if (fmt.sequence) this.sb.mode = 'sequence'
    if (fmt.duration > 0) ms.duration = fmt.duration
    const end = size && fmt.duration ? { time: fmt.duration, offset: size } : null
    this.index = new SeekIndex({ time: 0, offset: fmt.first }, end)
    for (const m of fmt.marks) this.index.add(m.time, m.offset)
    const rate = size && fmt.duration ? (size - fmt.first) / fmt.duration : DEFAULT_BYTE_RATE
    this.ahead = aheadSeconds(rate)
    this.listen(el, 'seeking', () => this.onSeeking())
    this.listen(el, 'timeupdate', () => this.wake())
    this.listen(el, 'play', () => this.wake())
    this.listen(this.sb, 'error', () => this.fail())
    this.listen(ms, 'sourceclose', () => this.close())
    life.signal.addEventListener('abort', () => this.close(), { once: true })
  }

  private listen(target: EventTarget, type: string, fn: () => void) {
    target.addEventListener(type, fn)
    this.off.push(() => target.removeEventListener(type, fn))
  }

  /** Элемент всё ещё играет эту сессию. */
  get attached() {
    return !this.fellBack && this.el.src === this.blobUrl
  }

  /** Первая порция: заголовок уже прочитан, дальше тем же чтением или прыжком на `atSec`. */
  async start(p: Probe, atSec: number) {
    if (this.fmt.init) await this.append(this.gen, this.fmt.init)
    if (atSec > START_JUMP_SEC) {
      // у MP3 без init-сегмента элемент ещё не знает метаданных, и currentTime ничего не сделает —
      // позицию ставит jump, когда придёт первая порция
      p.ctrl.abort()
      return this.jump(atSec)
    }
    this.ctrl = p.ctrl
    const cut = this.fmt.cutter(this.fmt.first, 0)
    const gen = this.gen
    await this.feed(gen, cut(p.head.subarray(this.fmt.first)))
    // probe уже прочитал хотя бы заголовок. Даже если короткий 206 закончился на нём,
    // это успешная порция, за следующей идём сразу.
    void this.pump(gen, p.reader, p.head.length, cut, true)
  }

  /** Сломалось — тот же файл ссылкой с той же позиции; MSE для адреса больше не пробуем. */
  fail() {
    if (!this.attached) return
    this.fellBack = true
    remember(this.url)
    const { el } = this
    // после прыжка элемент ещё стоит на старом месте — берём цель прыжка
    const at = this.snapTo ?? el.currentTime
    const playing = !el.paused
    this.life.abort()
    plain(el, this.url, at)
    fallbacks.set(el, el.src)
    if (playing) void playEl(el).catch(() => {})
  }

  close() {
    if (this.closed) return
    this.closed = true
    this.gen++
    this.ctrl?.abort()
    this.wake()
    for (const off of this.off) off()
  }

  private wake() {
    const all = this.wakers
    this.wakers = []
    for (const w of all) w()
  }

  private sleep(): Promise<void> {
    return new Promise((resolve) => this.wakers.push(resolve))
  }

  private bufferedEnd(): number {
    const t = this.el.currentTime
    for (const [s, e] of rangesOf(this.sb.buffered)) if (s <= t + START_JUMP_SEC && e >= t) return e
    return t
  }

  private async idle() {
    while (this.sb.updating) await until(this.sb, 'updateend', this.life.signal)
  }

  private async remove(range: readonly [number, number] | null) {
    if (!range) return
    await this.idle()
    this.sb.remove(range[0], range[1])
    await this.idle()
  }

  private async append(gen: number, bytes: Uint8Array) {
    for (let tries = 0; ; ) {
      await this.idle()
      if (gen !== this.gen) return
      try {
        this.sb.appendBuffer(bytes as BufferSource)
        await this.idle()
        return
      } catch (e) {
        if ((e as Error).name !== 'QuotaExceededError') throw e
        const range = evictRange(rangesOf(this.sb.buffered), this.el.currentTime, true)
        if (range && tries++ < RECONNECTS) await this.remove(range)
        else await this.sleep()
      }
    }
  }

  private async feed(gen: number, cut: Cut) {
    if (!cut.bytes || gen !== this.gen) return
    await this.append(gen, cut.bytes)
    if (gen !== this.gen) return
    if (this.exact) for (const m of cut.marks) this.index.add(m.time, m.offset)
    const first = rangesOf(this.sb.buffered)[0]
    if (this.snapTo !== null && first) {
      const want = Math.max(this.snapTo, first[0])
      this.snapTo = null
      if (Math.abs(this.el.currentTime - want) > SNAP_EPSILON_SEC) this.el.currentTime = want
    }
    await this.remove(evictRange(rangesOf(this.sb.buffered), this.el.currentTime))
  }

  private async pump(gen: number, reader: Reader, pos: number, cut: Cutter, got = false) {
    this.fetching = true
    let reconnects = 0
    // переподключиться с `pos`; бюджет попыток тратится, только пока подряд ничего не приходит
    const reconnect = async (cause: unknown): Promise<boolean> => {
      let error = cause
      for (;;) {
        if (reconnects >= RECONNECTS) throw error
        await pause(RECONNECT_PAUSE_MS * ++reconnects, this.life.signal)
        if (gen !== this.gen) return false
        try {
          reader = await this.connect(pos)
          got = false
          return true
        } catch (err) {
          error = err
        }
      }
    }
    try {
      for (;;) {
        while (gen === this.gen && aheadFull(this.bufferedEnd(), this.el.currentTime, this.ahead)) await this.sleep()
        if (gen !== this.gen) return
        let r: ReadableStreamReadResult<Uint8Array>
        try {
          r = await reader.read()
        } catch (e) {
          if (gen !== this.gen || !(await reconnect(e))) return
          continue
        }
        if (gen !== this.gen) return
        if (r.done && this.size && pos < this.size) {
          // аудио-сервер отдаёт кэш кусками (короткий 206) — следующий кусок с того же байта
          if (got) {
            reconnects = 0
            try {
              reader = await this.connect(pos)
              got = false
            } catch (e) {
              if (gen !== this.gen || !(await reconnect(e))) return
            }
          } else if (!(await reconnect(new Error(`mse: поток кончился на ${pos} из ${this.size}`)))) return
          continue
        }
        if (r.done) {
          await this.feed(gen, cut(null))
          if (gen !== this.gen) return
          this.fetching = false
          await this.idle()
          if (this.ms.readyState === 'open') this.ms.endOfStream()
          return
        }
        if (r.value.length) {
          got = true
          reconnects = 0
        }
        pos += r.value.length
        await this.feed(gen, cut(r.value))
      }
    } catch (e) {
      if (gen === this.gen && !this.closed && !(e instanceof Cancelled)) this.fail()
    } finally {
      if (gen === this.gen) this.fetching = false
    }
  }

  private async connect(offset: number): Promise<Reader> {
    const ctrl = new AbortController()
    this.ctrl?.abort()
    this.ctrl = ctrl
    return (await open(this.url, offset, ctrl.signal)).reader
  }

  private onSeeking() {
    const t = this.el.currentTime
    if (seekPlan(t, rangesOf(this.sb.buffered), this.fetching) === 'jump') void this.jump(t)
    else this.wake()
  }

  /** Перемотка мимо буфера: всё старое долой и чтение с места, где в файле лежит `t`. */
  private async jump(t: number) {
    const gen = ++this.gen
    this.ctrl?.abort()
    this.fetching = false
    this.wake()
    try {
      await this.idle()
      if (gen !== this.gen) return
      if (this.ms.readyState === 'open') this.sb.abort()
      if (this.sb.buffered.length) await this.remove([0, Infinity])
      if (gen !== this.gen) return
      const end = this.fmt.duration ? this.fmt.duration - END_GUARD_SEC : Infinity
      const loc = this.index.locate(Math.max(0, Math.min(end, t) - this.fmt.lead))
      if (this.fmt.sequence) this.sb.timestampOffset = loc.time
      // время MP3 после прыжка — от оценки, в индекс его не кладём
      this.exact = !this.fmt.sequence || loc.offset === this.fmt.first
      this.snapTo = t
      const cut = this.fmt.cutter(loc.offset, loc.time)
      const reader = await this.connect(loc.offset)
      if (gen !== this.gen) return void reader.cancel().catch(() => {})
      void this.pump(gen, reader, loc.offset, cut)
    } catch (e) {
      if (gen === this.gen && !this.closed && !(e instanceof Cancelled) && (e as Error).name !== 'AbortError') this.fail()
    }
  }
}

// ——— наружу ———

/** Старое MSE с элемента долой (новый трек, HLS, остановка). */
export function releaseMse(el: HTMLMediaElement) {
  lives.get(el)?.abort()
  lives.delete(el)
  sessions.delete(el)
}

function plain(el: HTMLMediaElement, url: string, atSec: number) {
  el.src = url
  setDeckOutput(el, 'file')
  if (atSec) el.currentTime = atSec
}

/** Можно ли пробовать этот файл через MSE. */
export function mseCandidate(url: string, quality: string): boolean {
  return typeof MediaSource !== 'undefined' && MSE_QUALITY.test(quality) && !failed.has(url)
}

/**
 * Файл в <audio>: через MSE, если это FLAC / MP3 и браузер умеет, иначе прямой ссылкой. Промис
 * кончается, когда элемент получил источник (для MSE — первая порция ушла в буфер).
 */
export async function mountFile(el: HTMLAudioElement, url: string, quality: string, atSec: number, useMse: boolean) {
  releaseMse(el)
  if (!useMse || !mseCandidate(url, quality)) return plain(el, url, atSec)
  const life = new AbortController()
  lives.set(el, life)
  const live = () => !life.signal.aborted
  let p: Probe | null = null
  try {
    p = await probe(url, life.signal)
  } catch {
    // сеть или аудио-сервер — ссылкой; если и там беда, ошибку покажет сам <audio>
    if (live()) plain(el, url, atSec)
    return
  }
  if (!live()) return
  if (!p || !MediaSource.isTypeSupported(p.format.mime)) {
    p?.ctrl.abort()
    remember(url)
    lives.delete(el)
    return plain(el, url, atSec)
  }
  const probed = p
  const ms = new MediaSource()
  const objectUrl = URL.createObjectURL(ms)
  el.src = objectUrl
  setDeckOutput(el, 'stream')
  try {
    await until(ms, 'sourceopen', life.signal)
    URL.revokeObjectURL(objectUrl)
    const session = new Session(el, url, objectUrl, ms, probed.format, probed.size, life)
    sessions.set(el, session)
    await session.start(probed, atSec)
  } catch (e) {
    URL.revokeObjectURL(objectUrl)
    probed.ctrl.abort()
    if (!live() || e instanceof Cancelled) return
    const session = sessions.get(el)
    if (session?.attached) session.fail()
    else if (!session) {
      remember(url)
      life.abort()
      plain(el, url, atSec)
    }
  }
}

/** Ошибка <audio>: если играло через MSE — переключиться на ссылку и сказать «разобрались». */
export function recoverMse(el: HTMLMediaElement): boolean {
  const session = sessions.get(el)
  if (!session?.attached) return false
  session.fail()
  return true
}

/** `play()`, который переживает подмену источника на ссылку прямо во время запуска. */
export async function playEl(el: HTMLMediaElement, mayRetry: () => boolean = () => true) {
  const src = el.src
  try {
    await el.play()
  } catch (e) {
    const fellBack = el.src !== src && el.src === fallbacks.get(el)
    if ((e as Error).name !== 'AbortError' || !fellBack || !mayRetry()) throw e
    await el.play()
  }
}
