import { describe, expect, it } from 'vitest'
import { align, alignmentKey, fit, type Alignment } from './drift'
import type { Lyrics } from './types'

const original: Lyrics = { source: 'sonar', isSynced: true,
  lines: [0, 10, 60, 110, 160].map(time => ({
    text: String(time), time, duration: 4, isBackground: false,
    words: [{ text: 'A', time: time + 1, duration: 2, isBackground: false, hasSpaceAfter: false }],
  })) }
const marks: Alignment = [{ line: 1, at: 12 }, { line: 3, at: 114 }]

describe('местная коррекция текста', () => {
  it('начало, середина, конец, слова и возврат к исходнику без накопления', () => {
    const result = align(original, marks)
    expect(result.lines.map(x => x.time)).toEqual([expect.closeTo(1.8), 12, 63, 114, 165])
    expect(result.lines[2].words![0].time).toBeCloseTo(64.02)
    expect(result.lines[2].words![0].duration).toBeCloseTo(2.04)
    expect(align(original, null)).toBe(original)
    expect(original.lines.map(x => x.time)).toEqual([0, 10, 60, 110, 160])
  })
  it('обрезает отрицательное начало и конец по отдельности', () => {
    const row = align(original, [{ line: 1, at: 7 }, { line: 3, at: 107 }]).lines[0]
    expect([row.time, row.duration, row.words![0].duration]).toEqual([0, 1, 0])
  })
  it('игнорирует перепутанные или испорченные отметки и различает версии и владельцев', () => {
    for (const b of [marks[0], {line: 2, at: 13}, {line: 99, at: 10}, {line: 2, at: NaN}])
      expect(fit(original, [marks[0], b])).toBeNull()
    const key = alignmentKey('a', 'sc:1', original)
    expect(alignmentKey('b', 'sc:1', original)).not.toBe(key)
    expect(alignmentKey('a', 'ym:1', original)).not.toBe(key)
    expect(alignmentKey('a', 'sc:1', {...original, lines: original.lines.slice(1)})).not.toBe(key)
    expect(alignmentKey(null, 'sc:1', original)).toBeNull()
  })
})
