import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'
import { MORE } from './flac'
import { sniff } from './sniff'

const read = (name: string) => new Uint8Array(readFileSync(new URL(`./fixtures/${name}`, import.meta.url)))
const bytes = (s: string) => new TextEncoder().encode(s.padEnd(64, '\0'))

describe('sniff', () => {
  it('FLAC и MP3 из файлов', () => {
    expect(sniff(read('tone.flac'))).toBe('flac')
    expect(sniff(read('tone-vbr.mp3'))).toBe('mp3')
  })

  it('FLAC за ID3', () => {
    const flac = read('tone.flac')
    const tag = new Uint8Array([0x49, 0x44, 0x33, 4, 0, 0, 0, 0, 0, 2, 0, 0])
    const b = new Uint8Array(tag.length + flac.length)
    b.set(tag)
    b.set(flac, tag.length)
    expect(sniff(b)).toBe('flac')
  })

  it('чужие форматы', () => {
    expect(sniff(bytes('OggS'))).toBe('other')
    expect(sniff(bytes('RIFF....WAVE'))).toBe('other')
    expect(sniff(bytes('\0\0\0\x20ftypM4A '))).toBe('other')
    expect(sniff(new Uint8Array([0xff, 0xf1, 0x50, 0x80, 0, 0, 0, 0, 0, 0, 0, 0]))).toBe('other')
    expect(sniff(bytes('просто текст'), true)).toBe('other')
  })

  it('мало байт — ждать', () => {
    expect(sniff(read('tone-vbr.mp3').subarray(0, 8))).toBe(MORE)
    expect(sniff(read('tone-vbr.mp3').subarray(0, 50))).toBe(MORE)
  })
})
