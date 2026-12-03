import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'
import { FlacFramer, crc16, isFlac, parseFlacHeader, parseFrameHeader, type FlacFrame } from './flac'

const file = new Uint8Array(readFileSync(new URL('./fixtures/tone.flac', import.meta.url)))

function frameAll(from: number, step: number): FlacFrame[] {
  const head = parseFlacHeader(file)!
  const framer = new FlacFramer(head.info, from)
  const out: FlacFrame[] = []
  for (let p = from; p < file.length; p += step) out.push(...framer.push(file.subarray(p, Math.min(file.length, p + step))))
  out.push(...framer.end())
  return out
}

describe('FLAC', () => {
  it('читает STREAMINFO', () => {
    expect(isFlac(file)).toBe(true)
    const head = parseFlacHeader(file)!
    expect(head.info).toMatchObject({ sampleRate: 8000, channels: 1, bitsPerSample: 16, totalSamples: 16000, maxBlock: 576 })
    expect(head.info.raw.length).toBe(34)
    expect(file[head.firstFrame]).toBe(0xff)
  })

  it('ждёт байты, пока заголовок не целый', () => {
    expect(parseFlacHeader(file.subarray(0, 40))).toBeNull()
    expect(() => parseFlacHeader(new Uint8Array([1, 2, 3, 4, 5]))).toThrow()
  })

  it('режет весь файл на кадры с точными номерами сэмплов', () => {
    const frames = frameAll(parseFlacHeader(file)!.firstFrame, 1000)
    const samples = frames.reduce((n, f) => n + f.blockSize, 0)
    expect(samples).toBe(16000)
    frames.forEach((f, i) => {
      expect(f.sample).toBe(i * 576)
      expect(crc16(f.data, 0, f.data.length)).toBe(0)
    })
    expect(frames.at(-1)!.offset + frames.at(-1)!.data.length).toBe(file.length)
  })

  it('нарезка не зависит от размера кусков', () => {
    const first = parseFlacHeader(file)!.firstFrame
    const a = frameAll(first, 1).map((f) => [f.sample, f.offset, f.data.length])
    const b = frameAll(first, 7777).map((f) => [f.sample, f.offset, f.data.length])
    expect(a).toEqual(b)
  })

  it('после прыжка в середину находит ближайший кадр', () => {
    const all = frameAll(parseFlacHeader(file)!.firstFrame, 4096)
    const mid = all[10].offset + 3
    const frames = frameAll(mid, 512)
    expect(frames[0].sample).toBe(11 * 576)
    expect(frames[0].offset).toBe(all[11].offset)
    expect(frames.length).toBe(all.length - 11)
  })

  it('не принимает мусор за заголовок кадра', () => {
    const info = parseFlacHeader(file)!.info
    expect(parseFrameHeader(new Uint8Array([0xff, 0xf8, 0x00, 0x00, 0, 0]), 0, info)).toBeNull()
    expect(parseFrameHeader(new Uint8Array([0xff]), 0, info)).toBe('more')
  })
})
