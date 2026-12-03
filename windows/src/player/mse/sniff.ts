// Что за файл пришёл: FLAC и MP3 идут через MSE, остальное (Ogg, MP4, WAV, ADTS) — прямой ссылкой.

import { ascii } from './bytes'
import { MORE, isFlac } from './flac'
import { id3Size, parseMp3Start } from './mp3'

export type Sniffed = 'flac' | 'mp3' | 'other'

const OTHER_MAGIC = ['OggS', 'RIFF']

export function sniff(b: Uint8Array, final = false): Sniffed | typeof MORE {
  if (b.length < 12 && !final) return MORE
  if (b.length >= 8 && ascii(b, 4, 4) === 'ftyp') return 'other'
  if (b.length >= 4 && OTHER_MAGIC.includes(ascii(b, 0, 4))) return 'other'
  if (isFlac(b)) return 'flac'
  const skip = id3Size(b)
  if (skip === MORE) return final ? 'other' : MORE
  if (skip > 0) {
    if (b.length < skip + 4) return final ? 'other' : MORE
    if (isFlac(b, skip)) return 'flac'
  }
  // ADTS (AAC): та же синхронизация 0xFFF, но слой 0
  if (b[skip] === 0xff && (b[skip + 1] & 0xf6) === 0xf0) return 'other'
  const mp3 = parseMp3Start(b, final)
  if (mp3 === MORE) return MORE
  return mp3 ? 'mp3' : 'other'
}
