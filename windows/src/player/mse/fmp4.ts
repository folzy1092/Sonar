// FLAC в фрагментированный MP4 (ISO BMFF + «FLAC in ISOBMFF»): MSE Chromium берёт
// `audio/mp4; codecs="flac"`, а голый FLAC — нет. Один кадр FLAC = один сэмпл MP4,
// шкала времени дорожки = частота дискретизации, так что время кадра — его номер сэмпла.

import { concatAll } from './bytes'
import type { FlacFrame, StreamInfo } from './flac'

export const FLAC_MP4 = 'audio/mp4; codecs="flac"'

const TRACK_ID = 1
const MOVIE_TIMESCALE = 1000
const UNIT = 0x0001_0000
const MATRIX = [UNIT, 0, 0, 0, UNIT, 0, 0, 0, 0x4000_0000]
const TRUN_FLAGS = 0x000301 // data-offset + длительность и размер у каждого сэмпла
const TFHD_BASE_IS_MOOF = 0x020000

const enc = new TextEncoder()

class Writer {
  private parts: number[] = []
  u8(v: number) {
    this.parts.push(v & 0xff)
    return this
  }
  u16(v: number) {
    return this.u8(v >> 8).u8(v)
  }
  u32(v: number) {
    return this.u16(Math.floor(v / 0x10000) & 0xffff).u16(v & 0xffff)
  }
  u64(v: number) {
    return this.u32(Math.floor(v / 2 ** 32)).u32(v >>> 0)
  }
  zeros(n: number) {
    for (let i = 0; i < n; i++) this.u8(0)
    return this
  }
  str(s: string) {
    for (const c of enc.encode(s)) this.u8(c)
    return this
  }
  bytes() {
    return Uint8Array.from(this.parts)
  }
}

function box(type: string, ...payload: Uint8Array[]): Uint8Array {
  const body = concatAll(payload)
  const head = new Writer().u32(8 + body.length).str(type).bytes()
  return concatAll([head, body])
}

function full(type: string, version: number, flags: number, body: Writer | Uint8Array, ...children: Uint8Array[]) {
  const head = new Writer().u8(version).u8(flags >> 16).u16(flags & 0xffff).bytes()
  return box(type, head, body instanceof Writer ? body.bytes() : body, ...children)
}

const matrix = (w: Writer) => MATRIX.reduce((acc, v) => acc.u32(v), w)

/** `dfLa`: блок STREAMINFO с флагом «последний». */
function dfLa(info: StreamInfo) {
  const w = new Writer().u8(0x80).u8(0).u16(info.raw.length)
  return full('dfLa', 0, 0, concatAll([w.bytes(), info.raw]))
}

function fLaC(info: StreamInfo) {
  const w = new Writer()
    .zeros(6)
    .u16(1) // data_reference_index
    .zeros(8)
    .u16(info.channels)
    .u16(info.bitsPerSample)
    .zeros(4)
    .u32(info.sampleRate < 0x10000 ? info.sampleRate * 0x10000 : 0)
  return box('fLaC', w.bytes(), dfLa(info))
}

export function flacInit(info: StreamInfo): Uint8Array {
  const ftyp = box('ftyp', new Writer().str('isom').u32(0x200).str('isomiso6mp41').bytes())
  const mvhd = full('mvhd', 0, 0, matrix(new Writer().u32(0).u32(0).u32(MOVIE_TIMESCALE).u32(0).u32(UNIT).u16(0x0100).zeros(10)).zeros(24).u32(TRACK_ID + 1))
  const tkhd = full('tkhd', 0, 3, matrix(new Writer().u32(0).u32(0).u32(TRACK_ID).zeros(4).u32(0).zeros(8).u16(0).u16(0).u16(0x0100).zeros(2)).u32(0).u32(0))
  const mdhd = full('mdhd', 0, 0, new Writer().u32(0).u32(0).u32(info.sampleRate).u32(0).u16(0x55c4).u16(0))
  const hdlr = full('hdlr', 0, 0, new Writer().u32(0).str('soun').zeros(12).str('SoundHandler').u8(0))
  const dinf = box('dinf', full('dref', 0, 0, new Writer().u32(1), full('url ', 0, 1, new Uint8Array(0))))
  const stbl = box(
    'stbl',
    full('stsd', 0, 0, new Writer().u32(1), fLaC(info)),
    full('stts', 0, 0, new Writer().u32(0)),
    full('stsc', 0, 0, new Writer().u32(0)),
    full('stsz', 0, 0, new Writer().u32(0).u32(0)),
    full('stco', 0, 0, new Writer().u32(0)),
  )
  const minf = box('minf', full('smhd', 0, 0, new Writer().u16(0).u16(0)), dinf, stbl)
  const trak = box('trak', tkhd, box('mdia', mdhd, hdlr, minf))
  const mvex = box('mvex', full('trex', 0, 0, new Writer().u32(TRACK_ID).u32(1).u32(0).u32(0).u32(0)))
  return concatAll([ftyp, box('moov', mvhd, trak, mvex)])
}

/** Кадры подряд → `moof` + `mdat`. */
export function flacSegment(frames: FlacFrame[], sequence: number): Uint8Array {
  if (!frames.length) throw new Error('fmp4: пустой сегмент')
  const trunSize = 8 + 4 + 4 + 4 + frames.length * 8
  const mfhd = full('mfhd', 0, 0, new Writer().u32(sequence))
  const tfhd = full('tfhd', 0, TFHD_BASE_IS_MOOF, new Writer().u32(TRACK_ID))
  const tfdt = full('tfdt', 1, 0, new Writer().u64(frames[0].sample))
  const moofSize = 8 + mfhd.length + 8 + tfhd.length + tfdt.length + trunSize
  const trun = new Writer().u32(frames.length).u32(moofSize + 8)
  for (const f of frames) trun.u32(f.blockSize).u32(f.data.length)
  const moof = box('moof', mfhd, box('traf', tfhd, tfdt, full('trun', 0, TRUN_FLAGS, trun)))
  if (moof.length !== moofSize) throw new Error('fmp4: размер moof не сошёлся')
  return concatAll([moof, box('mdat', ...frames.map((f) => f.data))])
}
