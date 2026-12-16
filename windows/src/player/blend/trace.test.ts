import { beforeEach, describe, expect, it } from 'vitest'
import { allowTrace, type DeckSnap, formatDeck, formatEvent, newTraceId, resetTraceLimiter, sourceOf } from './trace'

const deck: DeckSnap = {
  title: 'Song',
  artist: 'Band',
  ref: 'sc:123',
  via: null,
  bpm: 128,
  pos: 61.2,
  dur: 184,
  rate: 1.0667,
  preserves: true,
  vol: 0.84,
  state: 'playing',
}

describe('журнал переходов: формат строки (docs/BLEND_DIAG.md)', () => {
  it('ID — счётчик процесса и 4 hex, каждый раз новый', () => {
    const a = newTraceId()
    const b = newTraceId()
    expect(a).toMatch(/^t\d+-[0-9a-f]{4}$/)
    expect(a).not.toBe(b)
  })

  it('источник по префиксу ref', () => {
    expect(sourceOf('sc:1')).toBe('SoundCloud')
    expect(sourceOf('ym:1')).toBe('Yandex Music')
    expect(sourceOf('local:/a.mp3')).toBe('local')
    expect(sourceOf(null)).toBe('нет')
  })

  it('дек: название, исполнитель, источник, bpm, позиция, скорость, громкость, состояние', () => {
    expect(formatDeck(deck)).toBe('"Song" — Band [SoundCloud sc:123] bpm=128.0 pos=61.20/184.00 rate=1.067 pitch=keep vol=0.84 state=playing')
  })

  it('нет данных — так и пишем, резерв — через via', () => {
    const line = formatDeck({ ...deck, title: null, artist: null, bpm: null, pos: null, dur: null, via: 'yt', state: 'waiting(stalled)' })
    expect(line).toContain('title=нет')
    expect(line).toContain('bpm=нет')
    expect(line).toContain('pos=нет')
    expect(line).toContain('via YouTube Music')
    expect(line).toContain('state=waiting(stalled)')
    expect(formatDeck(null)).toBe('state=none')
  })

  it('кавычки и переводы строк в названии не ломают строку', () => {
    expect(formatDeck({ ...deck, title: 'a "b"\nc' })).toContain('"a b c"')
  })

  it('целая строка события: id, +мс, op, active, decks, оба дека, extra', () => {
    const line = formatEvent('PROMOTE_STARTED', { id: 't1-abcd', sinceMs: 1234.4, opMs: 0, activeFrom: 'A', activeTo: 'B', decks: 2 }, deck, null, 'ms=113')
    expect(line.startsWith('BLEND PROMOTE_STARTED id=t1-abcd +1234 op=0 active=A→B decks=2 | A: "Song"')).toBe(true)
    expect(line.endsWith('| B: state=none | ms=113')).toBe(true)
    expect(line).not.toMatch(/\n/)
  })
})

describe('журнал переходов: не чаще ~10 строк в секунду', () => {
  beforeEach(resetTraceLimiter)

  it('всплеск до 12 строк, дальше по 10 в секунду', () => {
    let ok = 0
    for (let i = 0; i < 100; i++) if (allowTrace(1000 + i, false)) ok++
    // 100 мс времени: 12 из ведра + ~1 пополнение
    expect(ok).toBeGreaterThanOrEqual(12)
    expect(ok).toBeLessThanOrEqual(14)
    expect(allowTrace(3000, false)).toBe(true)
  })

  it('прогресс отбрасывается первым, когда ведро наполовину пусто, события передачи дека — нет', () => {
    for (let i = 0; i < 7; i++) expect(allowTrace(1000, false)).toBe(true)
    expect(allowTrace(1000, true)).toBe(false)
    expect(allowTrace(1000, false)).toBe(true)
  })
})
