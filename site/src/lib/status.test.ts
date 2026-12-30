import { describe, expect, it } from 'vitest'
import {
  SERVICE_GROUPS,
  SONAR_ROWS,
  averageUptime,
  currentSample,
  formatDuration,
  formatUptime,
  historyWindow,
  lastDays,
  minutesSince,
  parseHistory,
  parseIncidents,
  parseStatus,
  uptimeState,
} from './status'
import type { HistoryDay } from './status'

const API_EXAMPLE = {
  state: 'degraded',
  title: 'Частичный сбой',
  uptime_30d: 99.87,
  listening_now: 3,
  listeners_24h: 7,
  users: 12,
  checked_at: 1_763_500_000_000,
  infra: [
    { id: 'api', name: 'API', icon: 'server', state: 'ok', ms: 42 },
    { id: 'bot', name: 'Бот', icon: 'bot', state: 'ok', ms: 120 },
  ],
  platforms: [{ id: 'yandex', name: 'Яндекс', icon: 'ym', state: 'degraded', ms: null }],
}

describe('parseStatus', () => {
  it('reads the API.md §9 response and merges infra with platforms', () => {
    const report = parseStatus(API_EXAMPLE)
    expect(report?.state).toBe('degraded')
    expect(report?.uptime30d).toBe(99.87)
    expect(report?.items.get('api')).toEqual({ id: 'api', state: 'ok', ms: 42 })
    expect(report?.items.get('yandex')?.state).toBe('degraded')
    expect(report?.people).toEqual({ online: 3, day: 7, users: 12 })
  })

  it('leaves people null when the server did not send them', () => {
    expect(parseStatus({ state: 'ok', checked_at: 1 })?.people).toEqual({ online: null, day: null, users: null })
  })

  it('represents no observations separately from a network failure', () => {
    expect(parseStatus({ state: 'unknown', checked_at: null })?.state).toBe('none')
    expect(parseStatus({ state: 'unknown', checked_at: 1700000000000 })?.checkedAt).toBe(1700000000000)
    expect(parseStatus({ state: 'unknown' })).toBe(null)
  })

  it('returns null for a foreign or broken response', () => {
    expect(parseStatus(null)).toBeNull()
    expect(parseStatus({ state: 'great', checked_at: 1 })).toBeNull()
    expect(parseStatus({ state: 'ok' })).toBeNull()
  })

  it('never promotes an empty or expired cached report to live green', () => {
    const green = parseStatus({ ...API_EXAMPLE, state: 'ok' })!
    expect(currentSample(green, API_EXAMPLE.checked_at)?.state).toBe('ok')
    const stale = currentSample(green, API_EXAMPLE.checked_at + 15 * 60_000 + 1)
    expect(stale?.state).toBe('none')
    expect(stale?.items.size).toBe(0)
    expect(stale?.checkedAt).toBe(API_EXAMPLE.checked_at)
    expect(currentSample({ ...green, items: new Map() }, API_EXAMPLE.checked_at)?.state).toBe('none')
  })

  it('drops items with unknown states instead of failing', () => {
    const report = parseStatus({ ...API_EXAMPLE, infra: [{ id: 'api', state: 'maybe' }, 'junk'] })
    expect(report?.items.has('api')).toBe(false)
    expect(report?.items.has('yandex')).toBe(true)
  })
})

describe('parseHistory', () => {
  it('keeps valid days and drops out-of-range percentages', () => {
    const days = parseHistory({
      days: [
        { date: '2026-11-17', items: { api: 100, bot: 101, site: 'x' } },
        { date: 7, items: {} }, { date: 'not-a-date', items: { api: 10 } }, { date: '2026-02-31', items: { api: 10 } },
      ],
    })
    expect(days).toEqual([{ date: '2026-11-17', items: { api: 100 } }])
  })

  it('returns an empty list for anything else', () => {
    expect(parseHistory(undefined)).toEqual([])
    expect(parseHistory({ days: 'no' })).toEqual([])
  })
})

describe('historyWindow', () => {
  it('uses only the 30 visible UTC dates, preserving an incident that crosses the boundary', () => {
    const start = Date.UTC(2026, 9, 20)
    const now = Date.UTC(2026, 10, 18, 23, 59)
    const incident = { id: 'api', from: start - 600_000, to: start + 300_000, minutes: 15, ongoing: false }
    const day = { date: '2026-10-20', items: { api: 80 } }
    const result = historyWindow({
      days: [{ date: '2026-10-19', items: { apple: 0 } }, day, { date: '2026-11-19', items: { api: 50 } }],
      incidents: [{ ...incident, from: start - 900_000, to: start }, incident],
    }, now)
    expect(result.days).toEqual([day])
    expect(result.incidents).toEqual([incident])
    expect(historyWindow({ days: [] }, now).incidents).toBeNull()
    const tomorrow = { date: '2026-11-19', items: { api: 50 } }
    const midnight = historyWindow({ days: [day, tomorrow], incidents: [incident] }, now + 60_000)
    expect(midnight.days).toEqual([tomorrow])
    expect(midnight.incidents).toEqual([])
  })
})

describe('parseIncidents', () => {
  const valid = { id: 'youtube', from: 1_797_000_000_000, to: 1_797_001_800_000, minutes: 30, ongoing: false }

  it('returns null when the server sent no incidents field or not an array', () => {
    expect(parseIncidents({ days: [] })).toBeNull()
    expect(parseIncidents({ days: [], incidents: 'no' })).toBeNull()
    expect(parseIncidents({ incidents: {} })).toBeNull()
    expect(parseIncidents(null)).toBeNull()
  })

  it('reads valid incidents in server order', () => {
    const second = { ...valid, id: 'api', ongoing: true }
    expect(parseIncidents({ incidents: [valid, second] })).toEqual([valid, second])
    expect(parseIncidents({ incidents: [] })).toEqual([])
  })

  it('drops broken elements', () => {
    const list = parseIncidents({
      incidents: [
        valid,
        'junk',
        null,
        { ...valid, id: 7 },
        { ...valid, from: 'x' },
        { ...valid, to: Number.NaN }, { ...valid, from: -1e90 }, { ...valid, to: 0 },
        { ...valid, minutes: -1 },
        { ...valid, minutes: undefined },
      ],
    })
    expect(list).toEqual([valid])
  })

  it('treats a missing or non-boolean ongoing as false', () => {
    const { ongoing: _ongoing, ...noFlag } = valid
    expect(parseIncidents({ incidents: [noFlag, { ...valid, ongoing: 'yes' }] })?.map((i) => i.ongoing)).toEqual([
      false,
      false,
    ])
  })
})

describe('formatDuration', () => {
  it('shows minutes under an hour', () => {
    expect(formatDuration(15, 'ru-RU')).toMatch(/15/)
  })

  it('shows whole hours without a zero-minutes tail', () => {
    const text = formatDuration(60, 'ru-RU')
    expect(text).toMatch(/1/)
    expect(text).not.toMatch(/0\s*мин/)
  })

  it('shows hours and the remaining minutes', () => {
    const text = formatDuration(75, 'ru-RU')
    expect(text).toMatch(/1/)
    expect(text).toMatch(/15/)
  })
})

describe('uptimeState', () => {
  it('colours a day by its uptime', () => {
    expect(uptimeState(100)).toBe('ok')
    expect(uptimeState(99.5)).toBe('ok')
    expect(uptimeState(97)).toBe('degraded')
    expect(uptimeState(80)).toBe('down')
    expect(uptimeState(undefined)).toBe('none')
    expect(uptimeState(null)).toBe('none')
  })
})

describe('lastDays', () => {
  it('returns 30 UTC dates ending today, oldest first', () => {
    const days = lastDays(Date.UTC(2026, 10, 18, 23, 59))
    expect(days).toHaveLength(30)
    expect(days[29]).toBe('2026-11-18')
    expect(days[0]).toBe('2026-10-20')
  })
})

describe('averageUptime', () => {
  it('averages only the days that have the service', () => {
    const history: HistoryDay[] = [
      { date: '2026-11-16', items: { api: 100 } },
      { date: '2026-11-17', items: { api: 98, bot: 100 } },
    ]
    expect(averageUptime(history, 'api')).toBe(99)
    expect(averageUptime(history, 'site')).toBeNull()
  })
})

describe('formatting', () => {
  it('formats uptime with the locale separator and never rounds up to 100', () => {
    expect(formatUptime(99.999, 'ru-RU')).toBe('99,99 %')
    expect(formatUptime(99.5, 'en-US')).toBe('99.50 %')
    expect(formatUptime(null, 'en-US')).toBe('—')
  })

  it('counts minutes since the check and clamps a clock ahead of the server', () => {
    expect(minutesSince(0, 5 * 60_000 + 59_000)).toBe(5)
    expect(minutesSince(10_000, 0)).toBe(0)
  })
})

describe('rows', () => {
  it('lists the public Sonar parts and every service group from SITE.md, with unique ids', () => {
    expect(SONAR_ROWS.map((r) => r.id)).toEqual(['api', 'bot', 'site'])
    expect(SERVICE_GROUPS.map((g) => g.title)).toEqual(['Поиск и звук', 'Тексты', 'Другое'])
    const ids = [...SONAR_ROWS, ...SERVICE_GROUPS.flatMap((g) => g.rows)].map((r) => r.id)
    expect(new Set(ids).size).toBe(ids.length)
    expect(ids).not.toContain('apple') // legacy iTunes reachability is not catalog health
  })
})
