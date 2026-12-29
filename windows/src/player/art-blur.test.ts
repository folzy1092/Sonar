import { describe, expect, it } from 'vitest'
import { blurArtwork, artworkExposure } from './art-blur'

/** Размытие тройным box-blur (≈ гаусс) по RGBA, края — отражением. */
export function legacyBlur(data: Uint8ClampedArray, w: number, h: number, radius: number) {
  let src = Float32Array.from(data)
  let dst = new Float32Array(data.length)
  const r = Math.max(1, Math.round(radius))
  const mirror = (i: number, n: number) => {
    const m = ((i % (2 * n)) + 2 * n) % (2 * n)
    return m < n ? m : 2 * n - m - 1
  }
  for (let pass = 0; pass < 3; pass++) {
    for (const horizontal of [true, false]) {
      const len = horizontal ? w : h
      const lines = horizontal ? h : w
      const at = (line: number, i: number) => 4 * (horizontal ? line * w + mirror(i, len) : mirror(i, len) * w + line)
      for (let line = 0; line < lines; line++) {
        for (let c = 0; c < 4; c++) {
          let sum = 0
          for (let k = -r; k <= r; k++) sum += src[at(line, k) + c]
          for (let i = 0; i < len; i++) {
            dst[at(line, i) + c] = sum / (2 * r + 1)
            sum += src[at(line, i + r + 1) + c] - src[at(line, i - r) + c]
          }
        }
      }
      ;[src, dst] = [dst, src]
    }
  }
  data.set(src)
}


function legacyExposure(d: Uint8ClampedArray): number {
  const lum: number[] = []
  let max = 0
  for (let i = 0; i < d.length; i += 4) {
    lum.push((0.2126 * d[i] + 0.7152 * d[i + 1] + 0.0722 * d[i + 2]) / 255)
    max = Math.max(max, d[i], d[i + 1], d[i + 2])
  }
  lum.sort((a, b) => a - b)
  return !lum.length || lum[Math.floor(lum.length / 2)] >= 0.58 ? 1 : Math.min(1.43, 0.221 / Math.max(0.12, max / 255))
}

function synthetic(w: number, h: number, seed: number) {
  return Uint8ClampedArray.from({ length: 4 * w * h }, () => {
    seed = (Math.imul(seed, 1664525) + 1013904223) >>> 0
    return seed >>> 24
  })
}

describe('artwork pixel-exact performance path', () => {
  for (const [w, h, radius] of [
    [1, 1, 16], [1, 7, 4], [13, 1, 16], [2, 3, 0], [9, 17, 1],
    [20, 7, 12.5], [192, 192, 12], [192, 192, 16],
  ]) {
    it(`${w}×${h} radius ${radius}: keeps all RGBA pixels identical`, () => {
      const expected = synthetic(w, h, w + h)
      const actual = expected.slice()
      legacyBlur(expected, w, h, radius)
      blurArtwork(actual, w, h, radius)
      expect(actual).toEqual(expected)
      expect(artworkExposure(actual)).toBe(legacyExposure(expected))
    })
  }
  it('threshold median handles ties, odd/ even sizes, and darkness exactly', () => {
    for (const seed of [1, 71, 255]) {
      for (let n = 0; n < 20; n++) {
        const data = synthetic(n, 1, seed)
        expect(artworkExposure(data)).toBe(legacyExposure(data))
      }
    }
    for (const values of [[0], [255], [0, 255], [0, 0, 255], [0, 255, 255], [147, 148, 148], [147, 147, 148, 148]]) {
      const data = Uint8ClampedArray.from(values.flatMap(v => [v, v, v, 255]))
      expect(artworkExposure(data)).toBe(legacyExposure(data))
    }
  })
})
