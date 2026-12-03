// Разбор MP3 для MSE: ID3, заголовки кадров, Xing/Info (число кадров, байт и оглавление) и нарезка
// потока на целые кадры. SourceBuffer `audio/mpeg` сам ставит время подряд, поэтому после прыжка
// время новой группы задаёт `timestampOffset`, а здесь только считаем, сколько сыграно.

import { MORE } from './flac'
import { ascii, concat, u32 } from './bytes'
import type { SeekMark } from './index'

type More = typeof MORE

export interface Mp3Header {
  /** 3 — MPEG1, 2 — MPEG2, 0 — MPEG2.5 */
  version: number
  /** 3 — Layer I, 2 — II, 1 — III */
  layer: number
  sampleRate: number
  /** кбит/с */
  bitrate: number
  channels: number
  size: number
  samples: number
}

export interface Xing {
  frames: number
  bytes: number
  /** 100 байт оглавления или null */
  toc: Uint8Array | null
}

export interface Mp3Start {
  /** первый кадр после ID3 (с Xing, если он есть) */
  audioStart: number
  /** первый кадр со звуком */
  firstAudio: number
  head: Mp3Header
  xing: Xing | null
}

export interface Mp3Frame {
  offset: number
  time: number
  data: Uint8Array
}

const BITRATES: Record<string, number[]> = {
  '3-3': [0, 32, 64, 96, 128, 160, 192, 224, 256, 288, 320, 352, 384, 416, 448],
  '3-2': [0, 32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384],
  '3-1': [0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320],
  '2-3': [0, 32, 48, 56, 64, 80, 96, 112, 128, 144, 160, 176, 192, 224, 256],
  '2-2': [0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160],
}
const RATES: Record<number, number[]> = {
  3: [44100, 48000, 32000],
  2: [22050, 24000, 16000],
  0: [11025, 12000, 8000],
}
const ID3_HEADER = 10
/** сколько байт после ID3 искать первый кадр */
const SYNC_WINDOW = 64 << 10
const TOC_SIZE = 100

/** Сколько байт занимает ID3v2 в `p` (0 — тега нет). */
export function id3Size(b: Uint8Array, p = 0): number | More {
  if (b.length < p + ID3_HEADER) return b.length >= p + 3 && ascii(b, p, 3) !== 'ID3' ? 0 : MORE
  if (ascii(b, p, 3) !== 'ID3') return 0
  const size = ((b[p + 6] & 0x7f) << 21) | ((b[p + 7] & 0x7f) << 14) | ((b[p + 8] & 0x7f) << 7) | (b[p + 9] & 0x7f)
  const footer = b[p + 5] & 0x10 ? ID3_HEADER : 0
  return ID3_HEADER + size + footer
}

export function parseMp3Header(b: Uint8Array, p: number): Mp3Header | null | More {
  if (p + 4 > b.length) return p < b.length && b[p] !== 0xff ? null : MORE
  if (b[p] !== 0xff || (b[p + 1] & 0xe0) !== 0xe0) return null
  const version = (b[p + 1] >> 3) & 3
  const layer = (b[p + 1] >> 1) & 3
  const bitIdx = b[p + 2] >> 4
  const srIdx = (b[p + 2] >> 2) & 3
  if (version === 1 || layer === 0 || bitIdx === 0 || bitIdx === 15 || srIdx === 3 || (b[p + 3] & 3) === 2) return null
  const pad = (b[p + 2] >> 1) & 1
  const table = BITRATES[`${version === 3 ? 3 : 2}-${version === 3 || layer === 3 ? layer : 2}`]
  const bitrate = table[bitIdx]
  const sampleRate = RATES[version][srIdx]
  const channels = b[p + 3] >> 6 === 3 ? 1 : 2
  const bps = bitrate * 1000
  let size: number
  let samples: number
  if (layer === 3) {
    size = (Math.floor((12 * bps) / sampleRate) + pad) * 4
    samples = 384
  } else if (layer === 2 || version === 3) {
    size = Math.floor((144 * bps) / sampleRate) + pad
    samples = 1152
  } else {
    size = Math.floor((72 * bps) / sampleRate) + pad
    samples = 576
  }
  return { version, layer, sampleRate, bitrate, channels, size, samples }
}

const sameStream = (a: Mp3Header, b: Mp3Header) => a.version === b.version && a.layer === b.layer && a.sampleRate === b.sampleRate

/** Кадр в `p` и сразу за ним ещё один такой же — тогда это точно поток, а не случайные 0xFFF. */
function confirmed(b: Uint8Array, p: number, final: boolean, ref?: Mp3Header): Mp3Header | null | More {
  const h = parseMp3Header(b, p)
  if (h === null || h === MORE) return h
  if (ref && !sameStream(h, ref)) return null
  const next = parseMp3Header(b, p + h.size)
  if (next === MORE) return final && p + h.size >= b.length ? h : MORE
  return next && sameStream(h, next) ? h : null
}

function parseXing(b: Uint8Array, p: number, h: Mp3Header): Xing | null {
  const crc = (b[p + 1] & 1) === 0 ? 2 : 0
  const side = h.version === 3 ? (h.channels === 1 ? 17 : 32) : h.channels === 1 ? 9 : 17
  let q = p + 4 + crc + side
  if (q + 8 > p + h.size) return null
  const tag = ascii(b, q, 4)
  if (tag !== 'Xing' && tag !== 'Info') return null
  const flags = u32(b, q + 4)
  q += 8
  const read = () => {
    const v = u32(b, q)
    q += 4
    return v
  }
  const frames = flags & 1 ? read() : 0
  const bytes = flags & 2 ? read() : 0
  const toc = flags & 4 && q + TOC_SIZE <= p + h.size ? b.slice(q, q + TOC_SIZE) : null
  return { frames, bytes, toc }
}

/** Начало файла: ID3, первый кадр, Xing. `MORE` — байтов мало, `null` — это не MP3. */
export function parseMp3Start(b: Uint8Array, final = false): Mp3Start | null | More {
  const skip = id3Size(b)
  if (skip === MORE) return MORE
  const limit = Math.min(b.length, skip + SYNC_WINDOW)
  for (let p = skip; p < limit; p++) {
    if (b[p] !== 0xff) continue
    const h = confirmed(b, p, final)
    if (h === MORE) return MORE
    if (!h) continue
    const xing = parseXing(b, p, h)
    return { audioStart: p, firstAudio: xing ? p + h.size : p, head: h, xing }
  }
  return b.length >= skip + SYNC_WINDOW || final ? null : MORE
}

/** Длительность, с: по Xing или (для CBR) по размеру файла. 0 — неизвестна. */
export function mp3Duration(s: Mp3Start, fileSize: number | null): number {
  if (s.xing?.frames) return (s.xing.frames * s.head.samples) / s.head.sampleRate
  if (fileSize && s.head.bitrate) return (fileSize - s.audioStart) / ((s.head.bitrate * 1000) / 8)
  return 0
}

/** Точки перемотки из оглавления Xing. */
export function xingMarks(s: Mp3Start, duration: number, fileSize: number | null): SeekMark[] {
  const toc = s.xing?.toc
  const bytes = s.xing?.bytes || (fileSize ? fileSize - s.audioStart : 0)
  if (!toc || !bytes || !duration) return []
  return Array.from(toc, (v, i) => ({ time: (duration * i) / TOC_SIZE, offset: s.audioStart + Math.floor((v / 256) * bytes) }))
}

/**
 * Режет поток MP3 на целые кадры с любой позиции. Время первого кадра — `time` (после прыжка —
 * оценка), дальше — точный счёт сэмплов.
 */
export class Mp3Framer {
  private buf: Uint8Array = new Uint8Array(0)
  private synced = false
  private samples = 0

  constructor(
    private readonly ref: Mp3Header,
    private at: number,
    private readonly time: number,
  ) {}

  push(chunk: Uint8Array): Mp3Frame[] {
    this.buf = concat(this.buf, chunk)
    return this.drain(false)
  }

  end(): Mp3Frame[] {
    return this.drain(true)
  }

  private drop(n: number) {
    this.buf = this.buf.subarray(n)
    this.at += n
  }

  private drain(final: boolean): Mp3Frame[] {
    const out: Mp3Frame[] = []
    for (;;) {
      if (!this.synced && !this.sync(final)) return out
      const h = parseMp3Header(this.buf, 0)
      if (h === MORE) return out
      if (!h || !sameStream(h, this.ref)) {
        this.synced = false
        this.drop(1)
        continue
      }
      if (this.buf.length < h.size) return out
      out.push({ offset: this.at, time: this.time + this.samples / this.ref.sampleRate, data: this.buf.slice(0, h.size) })
      this.samples += h.samples
      this.drop(h.size)
    }
  }

  private sync(final: boolean): boolean {
    const b = this.buf
    for (let p = 0; p < b.length; p++) {
      if (b[p] !== 0xff) continue
      const h = confirmed(b, p, final, this.ref)
      if (h === MORE) {
        if (final) continue
        this.drop(p)
        return false
      }
      if (h) {
        this.drop(p)
        this.synced = true
        return true
      }
    }
    this.drop(b.length)
    return false
  }
}
