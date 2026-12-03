import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'
import { ascii, u32 } from './bytes'
import { FlacFramer, parseFlacHeader } from './flac'
import { flacInit, flacSegment } from './fmp4'

const file = new Uint8Array(readFileSync(new URL('./fixtures/tone.flac', import.meta.url)))
const head = parseFlacHeader(file)!

/** Дерево боксов: тип → размер, вложенные по списку контейнеров. */
function walk(b: Uint8Array, from = 0, to = b.length, out: string[] = [], depth = 0): string[] {
  const containers = new Set(['moov', 'trak', 'mdia', 'minf', 'stbl', 'dinf', 'mvex', 'moof', 'traf'])
  let p = from
  while (p < to) {
    const size = u32(b, p)
    const type = ascii(b, p + 4, 4)
    expect(size).toBeGreaterThanOrEqual(8)
    expect(p + size).toBeLessThanOrEqual(to)
    out.push('  '.repeat(depth) + type)
    if (containers.has(type)) walk(b, p + 8, p + size, out, depth + 1)
    p += size
  }
  expect(p).toBe(to)
  return out
}

describe('fMP4 для FLAC', () => {
  it('init: правильная вложенность и STREAMINFO в dfLa', () => {
    const init = flacInit(head.info)
    const tree = walk(init).map((s) => s.trim())
    expect(tree).toEqual(['ftyp', 'moov', 'mvhd', 'trak', 'tkhd', 'mdia', 'mdhd', 'hdlr', 'minf', 'smhd', 'dinf', 'dref', 'stbl', 'stsd', 'stts', 'stsc', 'stsz', 'stco', 'mvex', 'trex'])
    const at = init.findIndex((_, i) => ascii(init, i, 4) === 'dfLa')
    expect(init[at + 8]).toBe(0x80)
    expect(init.subarray(at + 12, at + 12 + 34)).toEqual(head.info.raw)
    const fl = init.findIndex((_, i) => ascii(init, i, 4) === 'fLaC')
    expect(u32(init, fl + 4 + 24)).toBe(8000 * 0x10000)
  })

  it('сегмент: data_offset указывает на первый кадр в mdat', () => {
    const framer = new FlacFramer(head.info, head.firstFrame)
    const frames = [...framer.push(file.subarray(head.firstFrame)), ...framer.end()].slice(3, 8)
    const seg = flacSegment(frames, 4)
    expect(walk(seg).map((s) => s.trim())).toEqual(['moof', 'mfhd', 'traf', 'tfhd', 'tfdt', 'trun', 'mdat'])
    const trun = seg.findIndex((_, i) => ascii(seg, i, 4) === 'trun')
    expect(u32(seg, trun + 8)).toBe(5)
    const offset = u32(seg, trun + 12)
    expect(seg.subarray(offset, offset + frames[0].data.length)).toEqual(frames[0].data)
    const tfdt = seg.findIndex((_, i) => ascii(seg, i, 4) === 'tfdt')
    expect(u32(seg, tfdt + 12)).toBe(3 * 576)
  })
})
