import { describe, expect, it } from 'vitest'
import {
  acknowledge, emptyQueue, enqueue, evict, MAX_AGE_MS, MAX_BATCH_BYTES, MAX_BATCH_EVENTS, MAX_EVENTS, MAX_OPEN_MS, openObservation,
  outcomeEvent, parseQueue, startEvent, takeBatch, validEvent, type LaunchEvent,
} from './reliability'

const now = 1_800_000_000_000
const DAY = 86_400_000
const id = (n: number) => `00000000-0000-4000-8000-${n.toString(16).padStart(12, '0')}`
const FP = 'a'.repeat(64)
const event = (over: Partial<LaunchEvent> = {}): LaunchEvent => ({
  event_id: id(1), observation_id: id(2), kind: 'start', occurred_at: now,
  platform: 'windows', app_version: '1.0.1', build_id: '1442', channel: 'release', os_major: 10,
  device_family: 'windows_pc', observation_started_at: over.occurred_at ?? now, ...over,
})
it('различает запуски Mac и Windows и отклоняет чужое семейство', () => {
  expect(validEvent(event({ platform: 'macos', device_family: 'mac', os_major: 15 }), now)).toBe(true)
  expect(validEvent(event({ platform: 'macos' }), now)).toBe(false)
  expect(validEvent(event({ device_family: 'mac' }), now)).toBe(false)
})

/** Наблюдение из старта и исхода: `n` — номер, `at` — время старта. */
const observation = (n: number, at: number, kind: 'clean' | 'crash' = 'clean'): LaunchEvent[] => [
  event({ event_id: id(1000 + n * 2), observation_id: id(500 + n), occurred_at: at }),
  event({
    event_id: id(1001 + n * 2), observation_id: id(500 + n), kind, occurred_at: at + 1000, observation_started_at: at,
    ...(kind === 'crash' ? { category: 'native' as const, fingerprint: FP } : {}),
  }),
]

describe('очередь статистики запусков v2', () => {
  it('при отказе не восстанавливает и не принимает события', () => {
    expect(enqueue(emptyQueue(), event(), false, now)).toBeNull()
    expect(parseQueue(JSON.stringify({ v: 2, events: [event()] }), false, now)).toEqual(emptyQueue())
  })
  it('очередь v1 и повреждённое хранилище отбрасываются', () => {
    const v1 = { v: 1, identity: null, events: [{ ...event(), installation_id: id(3) }] }
    for (const raw of [JSON.stringify(v1), '{', '{"v":3,"events":[]}', 'x'.repeat(200_001)]) expect(parseQueue(raw, true, now)).toEqual(emptyQueue())
    expect(parseQueue(JSON.stringify({ v: 2, events: [event()] }), true, now).events).toHaveLength(1)
  })
  it('событие строго по контракту: ни идентификатора установки, ни лишних полей', () => {
    expect(validEvent({ ...event(), installation_id: id(3) }, now)).toBe(false)
    expect(validEvent({ ...event(), path: 'C:/private' }, now)).toBe(false)
    expect(validEvent({ ...event(), kind: 'crash', category: 'native', fingerprint: FP }, now)).toBe(true)
    expect(validEvent({ ...event(), kind: 'crash', category: 'native', fingerprint: 'C:/private' }, now)).toBe(false)
    expect(validEvent({ ...event(), kind: 'crash', category: 'weird', fingerprint: FP }, now)).toBe(false)
    expect(validEvent({ ...event(), kind: 'clean', category: 'native' }, now)).toBe(false)
    expect(validEvent(event({ event_id: 'AAAAAAAA-0000-4000-8000-000000000001' }), now)).toBe(false)
  })
  it('принимает только версии из двух–четырёх числовых частей длиной до девяти цифр', () => {
    for (const app_version of ['1.0', '1.0.1', '123456789.0.0.1']) expect(validEvent(event({ app_version }), now)).toBe(true)
    for (const app_version of ['1', '1.0.0.0.0', '1234567890.1', '1.0-beta', '1..0']) expect(validEvent(event({ app_version }), now)).toBe(false)
  })
  it('окна: 14 суток от начала наблюдения, исход не позже 7 суток, будущее не дальше 5 минут', () => {
    const crash = { kind: 'crash' as const, category: 'native' as const, fingerprint: FP }
    expect(validEvent(event({ ...crash, observation_started_at: now - 7 * DAY }), now)).toBe(true)
    expect(validEvent(event({ ...crash, observation_started_at: now - 7 * DAY - 1 }), now)).toBe(false)
    expect(validEvent(event({ ...crash, observation_started_at: now + 1 }), now)).toBe(false)
    expect(validEvent(event({ observation_started_at: now - 1 }), now)).toBe(false)
    const start = now - MAX_AGE_MS
    expect(validEvent(event({ occurred_at: start, observation_started_at: start }), now)).toBe(true)
    expect(validEvent(event({ occurred_at: start - 1, observation_started_at: start - 1 }), now)).toBe(false)
    expect(validEvent(event({ occurred_at: now + 300_000 }), now)).toBe(true)
    expect(validEvent(event({ occurred_at: now + 300_001 }), now)).toBe(false)
    const old = { ...event() } as Record<string, unknown>; delete old.observation_started_at
    expect(validEvent(old, now)).toBe(false)
  })
  it('при чтении старше 14 суток от старта выпадает, даже если исход свежий', () => {
    const at = now - 13 * DAY
    const fresh = observation(1, at)
    const queue = parseQueue(JSON.stringify({ v: 2, events: fresh }), true, now + 2 * DAY)
    expect(queue.events).toEqual([])
  })
  it('открытое наблюдение живёт 7 суток', () => {
    expect(openObservation(event(), now + MAX_OPEN_MS)).toBe(true)
    expect(openObservation(event(), now + MAX_OPEN_MS + 1)).toBe(false)
    expect(openObservation(event({ kind: 'clean', occurred_at: now + 1 }), now + 1)).toBe(false)
  })
  it('дубли по event_id не попадают в очередь', () => {
    const queue = enqueue(emptyQueue(), event(), true, now)!
    expect(enqueue(queue, event(), true, now)).toBeNull()
    expect(parseQueue(JSON.stringify({ v: 2, events: [event(), event()] }), true, now).events).toHaveLength(1)
  })
  it('enqueue не меняет прежнюю очередь', () => {
    const before = emptyQueue()
    const after = enqueue(before, event(), true, now)!
    expect(before.events).toEqual([])
    expect(after.events).toHaveLength(1)
  })
})

describe('вытеснение по наблюдению', () => {
  it('при переполнении уходит целиком самое старое наблюдение', () => {
    const events = Array.from({ length: 51 }, (_, i) => observation(i, now - (60 - i) * 60_000)).flat()
    expect(events).toHaveLength(102)
    const kept = evict(events)
    expect(kept).toHaveLength(100)
    expect(kept.some((e) => e.observation_id === id(500))).toBe(false)
    expect(kept.every((e) => e.observation_id !== id(500))).toBe(true)
  })
  it('самое старое определяется временем старта, а не порядком в очереди', () => {
    const newer = observation(1, now - 1000)
    const older = observation(2, now - 5000)
    const filler = Array.from({ length: 49 }, (_, i) => observation(10 + i, now - 100 - i)).flat()
    const kept = evict([...newer, ...older, ...filler])
    expect(kept.some((e) => e.observation_id === id(502))).toBe(false)
    expect(kept.some((e) => e.observation_id === id(501))).toBe(true)
  })
  it('наблюдения со сбоем уходят в последнюю очередь', () => {
    const crashed = observation(0, now - 10 * DAY, 'crash')
    const rest = Array.from({ length: 50 }, (_, i) => observation(1 + i, now - 1000 + i)).flat()
    const kept = evict([...crashed, ...rest])
    expect(kept).toHaveLength(100)
    expect(kept.filter((e) => e.kind === 'crash')).toHaveLength(1)
    expect(kept.some((e) => e.observation_id === id(501))).toBe(false)
  })
  it('если сбоями забито всё, уходит самое старое из них', () => {
    const events = Array.from({ length: 51 }, (_, i) => observation(i, now - 1000 + i, 'crash')).flat()
    const kept = evict(events)
    expect(kept).toHaveLength(100)
    expect(kept.some((e) => e.observation_id === id(500))).toBe(false)
  })
  it('enqueue укладывается в 100 событий', () => {
    let queue = emptyQueue()
    for (let i = 0; i < 60; i++) for (const e of observation(i, now - (100 - i) * 1000)) queue = enqueue(queue, e, true, now)!
    expect(queue.events).toHaveLength(MAX_EVENTS)
    expect(queue.events[0].observation_id).toBe(id(510))
  })
})

describe('пачки отправки', () => {
  it('не больше 50 событий', () => {
    const events = Array.from({ length: 80 }, (_, i) => event({ event_id: id(i + 1), observation_id: id(2000 + i) }))
    expect(takeBatch(events)).toHaveLength(MAX_BATCH_EVENTS)
    expect(takeBatch(events)[0].event_id).toBe(id(1))
  })
  it('не больше 32 КиБ JSON', () => {
    const events = Array.from({ length: 50 }, (_, i) => event({ event_id: id(i + 1), build_id: '1'.repeat(8000) }))
    const batch = takeBatch(events)
    expect(batch.length).toBeGreaterThan(0)
    expect(batch.length).toBeLessThan(50)
    expect(new TextEncoder().encode(JSON.stringify({ v: 2, events: batch })).length).toBeLessThanOrEqual(MAX_BATCH_BYTES)
    expect(new TextEncoder().encode(JSON.stringify({ v: 2, events: events.slice(0, batch.length + 1) })).length).toBeGreaterThan(MAX_BATCH_BYTES)
  })
  it('обычные 50 событий укладываются в лимит размера', () => {
    const events = Array.from({ length: 50 }, (_, i) => event({ event_id: id(i + 1), kind: 'crash', category: 'native', fingerprint: FP, observation_id: id(900 + i) }))
    expect(takeBatch(events)).toHaveLength(50)
  })
  it('пустая очередь — пустая пачка', () => {
    expect(takeBatch([])).toEqual([])
  })
  it('подтверждение удаляет только отправленные события', () => {
    let queue = enqueue(emptyQueue(), event(), true, now)!
    queue = enqueue(queue, event({ event_id: id(4) }), true, now)!
    expect(acknowledge(queue, [id(1)]).events.map((e) => e.event_id)).toEqual([id(4)])
    expect(queue.events).toHaveLength(2)
  })
})

describe('событие исхода', () => {
  const start = startEvent({ app_version: '1.0.1', build_id: '1442', channel: 'beta', os_major: 11 }, id(1), id(2), now)
  it('наследует поля старта, исход и время — из маркера', () => {
    const crash = outcomeEvent(start, { kind: 'crash', occurred_at: now + 5000, category: 'managed', fingerprint: FP }, id(3), now + 10_000)!
    expect(crash).toMatchObject({ kind: 'crash', observation_id: id(2), observation_started_at: now, occurred_at: now + 5000, channel: 'beta', category: 'managed' })
    expect(validEvent(crash, now + 10_000)).toBe(true)
    const clean = outcomeEvent(start, { kind: 'clean', occurred_at: now + 5000, category: 'native' }, id(4), now + 10_000)!
    expect(Object.keys(clean)).not.toContain('category')
  })
  it('вне окна исхода — нет события', () => {
    const ok = { kind: 'clean' as const, occurred_at: now + 1000 }
    expect(outcomeEvent(start, { ...ok, occurred_at: now - 1 }, id(3), now + 5000)).toBeNull()
    expect(outcomeEvent(start, { ...ok, occurred_at: now + 7 * DAY + 1 }, id(3), now + 8 * DAY)).toBeNull()
    expect(outcomeEvent(start, ok, id(3), now + 7 * DAY + 1)).toBeNull()
    expect(outcomeEvent(start, { ...ok, occurred_at: now + 10 * 60_000 }, id(3), now + 1000)).toBeNull()
    expect(outcomeEvent(start, { kind: 'crash', occurred_at: now + 1000, category: 'nope', fingerprint: FP }, id(3), now + 5000)).toBeNull()
  })
})
