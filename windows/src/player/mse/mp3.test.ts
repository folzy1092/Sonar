import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'
import { MORE } from './flac'
import { Mp3Framer, id3Size, mp3Duration, parseMp3Header, parseMp3Start, xingMarks, type Mp3Start } from './mp3'

const file = new Uint8Array(readFileSync(new URL('./fixtures/tone-vbr.mp3', import.meta.url)))

function frameAll(s: Mp3Start, chunk: number, from = s.firstAudio, time = 0) {
  const framer = new Mp3Framer(s.head, from, time)
  const out = []
  for (let p = from; p < file.length; p += chunk) out.push(...framer.push(file.subarray(p, Math.min(file.length, p + chunk))))
  out.push(...framer.end())
  return out
}

describe('MP3', () => {
  it('ID3 и заголовок кадра', () => {
    expect(id3Size(file)).toBe(0x2c)
    expect(id3Size(file.subarray(0, 5))).toBe(MORE)
    expect(id3Size(new Uint8Array([0xff, 0xf3, 0x70, 0xc0]))).toBe(0)
    expect(parseMp3Header(file, 0x2c)).toEqual({ version: 2, layer: 1, sampleRate: 22050, bitrate: 56, channels: 1, size: 182, samples: 576 })
    expect(parseMp3Header(new Uint8Array([0xff, 0xf3, 0xf0, 0xc0]), 0)).toBeNull()
    expect(parseMp3Header(new Uint8Array([0xff]), 0)).toBe(MORE)
  })

  it('начало файла: Xing с оглавлением', () => {
    expect(parseMp3Start(file.subarray(0, 40))).toBe(MORE)
    const s = parseMp3Start(file) as Mp3Start
    expect(s.audioStart).toBe(0x2c)
    expect(s.firstAudio).toBe(0x2c + 182)
    expect(s.xing).toMatchObject({ frames: 117, bytes: 3797 })
    expect(s.xing!.toc).toHaveLength(100)
    expect(mp3Duration(s, null)).toBeCloseTo((117 * 576) / 22050, 6)
    const marks = xingMarks(s, mp3Duration(s, null), file.length)
    expect(marks).toHaveLength(100)
    expect(marks[0]).toEqual({ time: 0, offset: 0x2c })
    expect(marks.every((m, i) => i === 0 || m.offset >= marks[i - 1].offset)).toBe(true)
  })

  it('кадры идут встык до конца файла, время — по сэмплам', () => {
    const s = parseMp3Start(file) as Mp3Start
    const frames = frameAll(s, file.length)
    expect(frames).toHaveLength(117)
    expect(frames[0].offset).toBe(s.firstAudio)
    for (let i = 1; i < frames.length; i++) expect(frames[i].offset).toBe(frames[i - 1].offset + frames[i - 1].data.length)
    const last = frames.at(-1)!
    expect(last.offset + last.data.length).toBe(file.length)
    expect(frames[10].time).toBeCloseTo((10 * 576) / 22050, 9)
    expect(frameAll(s, 1)).toEqual(frames)
  })

  it('с середины кадра находит следующий и считает время от оценки', () => {
    const s = parseMp3Start(file) as Mp3Start
    const all = frameAll(s, file.length)
    const got = frameAll(s, 333, all[20].offset + 5, 7)
    expect(got[0].offset).toBe(all[21].offset)
    expect(got[0].time).toBe(7)
    expect(got).toHaveLength(117 - 21)
  })

  it('не MP3 — null', () => {
    expect(parseMp3Start(new TextEncoder().encode('OggS'.padEnd(200, 'x')), true)).toBeNull()
    expect(CBR_DURATION()).toBeCloseTo(10, 6)
  })
})

/** CBR без Xing: длительность по размеру и битрейту. */
function CBR_DURATION() {
  const s: Mp3Start = {
    audioStart: 100,
    firstAudio: 100,
    head: { version: 3, layer: 1, sampleRate: 44100, bitrate: 128, channels: 2, size: 417, samples: 1152 },
    xing: null,
  }
  return mp3Duration(s, 100 + 16000 * 10)
}
