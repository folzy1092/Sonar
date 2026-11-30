import { describe, expect, it } from 'vitest'
import type { TrackStat } from './api'
import { fadeK, pickRecapTrack, trackFromStat } from './recap-music'

const stat = (ref: string): TrackStat => ({ ref, title: ref, artist: 'A', cover_url: null, plays: 1, ms: 1 })
const top = [stat('sc:1'), stat('ym:2'), stat('sc:3')]

describe('pickRecapTrack', () => {
  it('берёт трек №1', () => {
    expect(pickRecapTrack(top, () => true)?.ref).toBe('sc:1')
  })
  it('недоступный — следующий из топа', () => {
    expect(pickRecapTrack(top, (t) => t.ref !== 'sc:1')?.ref).toBe('ym:2')
  })
  it('уже не сыгравшие пропускает', () => {
    expect(pickRecapTrack(top, () => true, new Set(['sc:1', 'ym:2']))?.ref).toBe('sc:3')
  })
  it('никого — null', () => {
    expect(pickRecapTrack(top, () => false)).toBeNull()
    expect(pickRecapTrack([], () => true)).toBeNull()
  })
})

describe('trackFromStat', () => {
  it('переносит ref, название и обложку', () => {
    const tr = trackFromStat({ ...stat('sc:1'), cover_url: 'x' })
    expect([tr.ref, tr.title, tr.cover_url, tr.available]).toEqual(['sc:1', 'sc:1', 'x', true])
  })
})

describe('fadeK', () => {
  it('вход растёт 0→1, выход падает 1→0', () => {
    expect(fadeK(0, 'in')).toBe(0)
    expect(fadeK(1, 'in')).toBe(1)
    expect(fadeK(0, 'out')).toBe(1)
    expect(fadeK(1, 'out')).toBe(0)
    expect(fadeK(2, 'in')).toBe(1)
  })
})
