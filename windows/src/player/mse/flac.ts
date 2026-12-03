// Разбор FLAC для MSE: заголовок файла (STREAMINFO, SEEKTABLE) и нарезка потока на кадры.
// Кадр FLAC несёт свой номер сэмпла, так что время каждого кадра точное — и после перемотки тоже.
// Конец кадра — начало следующего, у которого сходятся CRC-8 заголовка, CRC-16 кадра и номер сэмпла.

import { ascii, concat, u16, u24, u32, u64 } from './bytes'

export interface StreamInfo {
  minBlock: number
  maxBlock: number
  maxFrame: number
  sampleRate: number
  channels: number
  bitsPerSample: number
  /** 0 — неизвестно */
  totalSamples: number
  /** 34 байта блока как есть — уходят в `dfLa` */
  raw: Uint8Array
}

export interface SeekPoint {
  sample: number
  /** от начала первого кадра */
  offset: number
}

export interface FlacHeader {
  info: StreamInfo
  seek: SeekPoint[]
  /** абсолютная позиция первого кадра */
  firstFrame: number
}

export interface FrameHeader {
  sample: number
  blockSize: number
}

export interface FlacFrame extends FrameHeader {
  /** абсолютная позиция кадра в файле */
  offset: number
  data: Uint8Array
}

export const MORE = 'more' as const
type More = typeof MORE

const STREAMINFO = 0
const SEEKTABLE = 3
const STREAMINFO_SIZE = 34
const SEEK_POINT_SIZE = 18
/** меньше кадра не бывает: заголовок 6 + подкадр 2 + CRC-16 2 */
const MIN_FRAME = 10
/** сколько искать конец кадра, если STREAMINFO не знает наибольший кадр */
const MAX_FRAME_FALLBACK = 4 << 20

const CRC8 = table(0x07, 8)
const CRC16 = table(0x8005, 16)

function table(poly: number, width: 8 | 16): Uint16Array {
  const top = 1 << (width - 1)
  const mask = (1 << width) - 1
  const t = new Uint16Array(256)
  for (let i = 0; i < 256; i++) {
    let c = i << (width - 8)
    for (let k = 0; k < 8; k++) c = c & top ? ((c << 1) ^ poly) & mask : (c << 1) & mask
    t[i] = c
  }
  return t
}

export function crc8(b: Uint8Array, from: number, to: number): number {
  let c = 0
  for (let i = from; i < to; i++) c = CRC8[c ^ b[i]]
  return c
}

export function crc16(b: Uint8Array, from: number, to: number): number {
  let c = 0
  for (let i = from; i < to; i++) c = CRC16[((c >> 8) ^ b[i]) & 0xff] ^ ((c << 8) & 0xffff)
  return c
}

export const isFlac = (b: Uint8Array, at = 0) => b.length >= at + 4 && ascii(b, at, 4) === 'fLaC'

/** Заголовок файла с позиции `start` (после ID3, если он есть). `null` — байтов пока мало. */
export function parseFlacHeader(b: Uint8Array, start = 0): FlacHeader | null {
  if (b.length < start + 4) return null
  if (!isFlac(b, start)) throw new Error('flac: нет метки fLaC')
  let p = start + 4
  let info: StreamInfo | null = null
  let seek: SeekPoint[] = []
  for (;;) {
    if (p + 4 > b.length) return null
    const last = (b[p] & 0x80) !== 0
    const type = b[p] & 0x7f
    const len = u24(b, p + 1)
    const body = p + 4
    if (body + len > b.length) return null
    if (type === STREAMINFO) info = parseStreamInfo(b.subarray(body, body + len))
    else if (type === SEEKTABLE) seek = parseSeekTable(b, body, len)
    p = body + len
    if (last) break
  }
  if (!info) throw new Error('flac: нет STREAMINFO')
  return { info, seek, firstFrame: p }
}

function parseStreamInfo(s: Uint8Array): StreamInfo {
  if (s.length < STREAMINFO_SIZE) throw new Error('flac: короткий STREAMINFO')
  const info: StreamInfo = {
    minBlock: u16(s, 0),
    maxBlock: u16(s, 2),
    maxFrame: u24(s, 7),
    sampleRate: (s[10] << 12) | (s[11] << 4) | (s[12] >> 4),
    channels: ((s[12] >> 1) & 7) + 1,
    bitsPerSample: (((s[12] & 1) << 4) | (s[13] >> 4)) + 1,
    totalSamples: (s[13] & 0x0f) * 2 ** 32 + u32(s, 14),
    raw: s.slice(0, STREAMINFO_SIZE),
  }
  if (!info.sampleRate || !info.maxBlock) throw new Error('flac: пустой STREAMINFO')
  return info
}

function parseSeekTable(b: Uint8Array, at: number, len: number): SeekPoint[] {
  const out: SeekPoint[] = []
  for (let p = at; p + SEEK_POINT_SIZE <= at + len; p += SEEK_POINT_SIZE) {
    const placeholder = u32(b, p) === 0xffffffff && u32(b, p + 4) === 0xffffffff
    if (!placeholder) out.push({ sample: u64(b, p), offset: u64(b, p + 8) })
  }
  return out
}

/** Номер кадра / сэмпла в «UTF-8» кодировке FLAC. */
function readUtf8Number(b: Uint8Array, p: number): { value: number; next: number } | null | More {
  if (p >= b.length) return MORE
  const first = b[p]
  if (first < 0x80) return { value: first, next: p + 1 }
  let extra: number
  let value: number
  if ((first & 0xe0) === 0xc0) [extra, value] = [1, first & 0x1f]
  else if ((first & 0xf0) === 0xe0) [extra, value] = [2, first & 0x0f]
  else if ((first & 0xf8) === 0xf0) [extra, value] = [3, first & 0x07]
  else if ((first & 0xfc) === 0xf8) [extra, value] = [4, first & 0x03]
  else if ((first & 0xfe) === 0xfc) [extra, value] = [5, first & 0x01]
  else if (first === 0xfe) [extra, value] = [6, 0]
  else return null
  if (p + extra >= b.length) return MORE
  for (let i = 1; i <= extra; i++) {
    const c = b[p + i]
    if ((c & 0xc0) !== 0x80) return null
    value = value * 64 + (c & 0x3f)
  }
  return { value, next: p + 1 + extra }
}

const RATES = [0, 88200, 176400, 192000, 8000, 16000, 22050, 24000, 32000, 44100, 48000, 96000]
const SAMPLE_BITS = [0, 8, 12, 0, 16, 20, 24, 32]

/**
 * Заголовок кадра в `b[p]`. `null` — не кадр этого файла (CRC-8 или поля не сходятся со STREAMINFO),
 * `MORE` — байтов не хватает, чтобы решить.
 */
export function parseFrameHeader(b: Uint8Array, p: number, info: StreamInfo): FrameHeader | null | More {
  if (p + 2 > b.length) return MORE
  if (b[p] !== 0xff || (b[p + 1] & 0xfe) !== 0xf8) return null
  if (p + 4 > b.length) return MORE
  const variable = (b[p + 1] & 1) === 1
  const bsCode = b[p + 2] >> 4
  const srCode = b[p + 2] & 0x0f
  const chCode = b[p + 3] >> 4
  const ssCode = (b[p + 3] >> 1) & 7
  if (bsCode === 0 || srCode === 15 || chCode > 10 || ssCode === 3 || b[p + 3] & 1) return null
  if ((chCode < 8 ? chCode + 1 : 2) !== info.channels) return null
  if (ssCode !== 0 && SAMPLE_BITS[ssCode] !== info.bitsPerSample) return null

  const num = readUtf8Number(b, p + 4)
  if (num === null || num === MORE) return num
  let q = num.next

  let blockSize: number
  if (bsCode === 1) blockSize = 192
  else if (bsCode <= 5) blockSize = 576 << (bsCode - 2)
  else if (bsCode >= 8) blockSize = 256 << (bsCode - 8)
  else {
    const n = bsCode === 6 ? 1 : 2
    if (q + n > b.length) return MORE
    blockSize = (n === 1 ? b[q] : u16(b, q)) + 1
    q += n
  }

  let rate = RATES[srCode] ?? 0
  if (srCode >= 12) {
    const n = srCode === 12 ? 1 : 2
    if (q + n > b.length) return MORE
    rate = srCode === 12 ? b[q] * 1000 : srCode === 13 ? u16(b, q) : u16(b, q) * 10
    q += n
  }
  if (srCode !== 0 && rate !== info.sampleRate) return null

  if (q + 1 > b.length) return MORE
  if (crc8(b, p, q) !== b[q]) return null
  return { sample: variable ? num.value : num.value * info.maxBlock, blockSize }
}

/**
 * Режет поток FLAC (с любой позиции, в том числе после перемотки) на целые кадры.
 * До первого настоящего заголовка байты пропускаются.
 */
export class FlacFramer {
  private buf: Uint8Array = new Uint8Array(0)
  private at: number
  private head: FrameHeader | null = null
  private next: FrameHeader | null = null
  private scan = 0
  private crc = 0
  private readonly maxFrame: number

  /** `offset` — абсолютная позиция первого байта, который придёт в `push` */
  constructor(
    private readonly info: StreamInfo,
    offset: number,
  ) {
    this.at = offset
    this.maxFrame = info.maxFrame ? info.maxFrame * 2 + 1024 : MAX_FRAME_FALLBACK
  }

  push(chunk: Uint8Array): FlacFrame[] {
    this.buf = concat(this.buf, chunk)
    return this.drain(false)
  }

  /** Поток кончился: отдать последний кадр, если он целый. */
  end(): FlacFrame[] {
    return this.drain(true)
  }

  private drop(n: number) {
    this.buf = this.buf.subarray(n)
    this.at += n
  }

  private drain(final: boolean): FlacFrame[] {
    const out: FlacFrame[] = []
    for (;;) {
      if (!this.head && !this.sync(final)) return out
      const end = this.findEnd(final)
      if (end === MORE) return out
      if (end === null) {
        // ложный заголовок: кадр так и не сошёлся — ищем следующий
        this.head = null
        this.drop(1)
        continue
      }
      out.push({ ...this.head!, offset: this.at, data: this.buf.slice(0, end) })
      this.drop(end)
      this.head = this.next
      this.next = null
      this.scan = 0
      this.crc = 0
    }
  }

  private sync(final: boolean): boolean {
    const b = this.buf
    for (let p = 0; p < b.length; p++) {
      if (b[p] !== 0xff) continue
      const h = parseFrameHeader(b, p, this.info)
      if (h === MORE) {
        if (final) continue
        this.drop(p)
        return false
      }
      if (h) {
        this.drop(p)
        this.head = h
        this.scan = 0
        this.crc = 0
        return true
      }
    }
    this.drop(b.length)
    return false
  }

  private findEnd(final: boolean): number | null | More {
    const b = this.buf
    const head = this.head!
    const want = head.sample + head.blockSize
    let { scan, crc } = this
    while (scan < b.length) {
      if (scan >= MIN_FRAME && crc === 0 && b[scan] === 0xff) {
        const h = parseFrameHeader(b, scan, this.info)
        if (h === MORE && !final) {
          this.scan = scan
          this.crc = crc
          return MORE
        }
        if (h && h !== MORE && h.sample === want) {
          this.next = h
          return scan
        }
      }
      crc = CRC16[((crc >> 8) ^ b[scan]) & 0xff] ^ ((crc << 8) & 0xffff)
      scan++
      if (scan > this.maxFrame) return null
    }
    this.scan = scan
    this.crc = crc
    if (!final) return MORE
    return crc === 0 && scan >= MIN_FRAME ? scan : null
  }
}
