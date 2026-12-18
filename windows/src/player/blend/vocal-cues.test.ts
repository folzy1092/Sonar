import { describe, expect, it } from 'vitest'
import type { Lyrics, Line } from '../../lyrics/core/types'
import { vocalTimingOf } from './vocal-cues'
import fixture from './vocal-cues.fixture.json'

const line = (time: number, text: string, extra: Partial<Line> = {}): Line => ({
  time, text, isBackground: false, duration: 100, ...extra,
})

const text = (tail: Line[] = []): Lyrics => ({
  isSynced: true,
  source: 'lrclib',
  lines: [3, 18, 30, 52, 70, 88, 98, 134, 174, 178].map((t) => line(t, 'A complete sung line')).concat(tail),
})

describe('vocal cues supplied to the blend planner', () => {
  it('does not stretch the last line to the end of the recording and applies the local playback offset', () => {
    const cues = vocalTimingOf(text([line(182, 'Yeah', { isBackground: true })]), 0.5, 225_000)!
    expect(cues.spans.at(-2)).toEqual({ startMs: 177_500, endMs: 178_980, role: 'main' })
    expect(cues.spans.at(-1)?.role).toBe('adlib')
  })

  it('retains a late recurring short refrain and a response by another performer', () => {
    const cues = vocalTimingOf(text([line(211, 'Go'), line(212, 'Go'), line(213, 'Go', { agent: 'other' })]), 0, 225_000)!
    expect(cues.spans.slice(-3).map((s) => s.role)).toEqual(['main', 'main', 'main'])
    expect(cues.spans.at(-1)?.startMs).toBe(213_000)
  })

  it('rejects unsynchronized, incomplete and implausibly mismatched text', () => {
    expect(vocalTimingOf({ ...text(), isSynced: false }, 0, 225_000)).toBeUndefined()
    expect(vocalTimingOf({ ...text(), lines: text().lines.slice(0, 2) }, 0, 225_000)).toBeUndefined()
    expect(vocalTimingOf(text(), 0, 600_000)).toBeUndefined()
  })
})

// Общие векторы с iOS (`BlendVocalCuesTests`) и Android (`BlendVocalCuesTest`): тот же текст — те же отрезки.
// Общие векторы с BlendVocalCuesTests.swift и BlendVocalCuesTest.kt; time: null — строка без времени (NaN).
interface VectorLine {
  time: number | null
  text: string
  isBackground: boolean
  duration: number
  agent?: string
  words?: { time: number; duration: number; isBackground: boolean }[]
}
interface VectorCase {
  name: string
  synced: boolean
  offsetSec: number
  durationMs: number
  lines: VectorLine[]
  expected: { confidence: number; spans: { startMs: number; endMs: number; role: string }[] } | null
}
const cases: VectorCase[] = fixture.cases

describe('shared vocal cue vectors', () => {
  for (const v of cases) {
    it(v.name, () => {
      const lines: Line[] = v.lines.map((l) => ({
        ...l, time: l.time ?? Number.NaN,
        words: l.words?.map((w) => ({ ...w, text: 'w', hasSpaceAfter: true })),
      }))
      const got = vocalTimingOf({ isSynced: v.synced, source: 'lrclib', lines }, v.offsetSec, v.durationMs) ?? null
      if (!v.expected) return expect(got).toBeNull()
      expect(got?.confidence).toBe(v.expected.confidence)
      expect(got?.spans.length).toBe(v.expected.spans.length)
      got?.spans.forEach((s, i) => {
        const e = v.expected!.spans[i]
        expect(s.role).toBe(e.role)
        expect(s.startMs).toBeCloseTo(e.startMs, 6)
        expect(s.endMs).toBeCloseTo(e.endMs, 6)
      })
    })
  }
})
