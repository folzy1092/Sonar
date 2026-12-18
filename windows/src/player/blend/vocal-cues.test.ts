import { describe, expect, it } from 'vitest'
import type { Lyrics, Line } from '../../lyrics/core/types'
import { vocalTimingOf } from './vocal-cues'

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
