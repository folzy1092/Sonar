import { describe, expect, it } from 'vitest'
import { acknowledge, emptyQueue, enqueue, identityFor, MAX_AGE_MS, MAX_EVENTS, parseQueue, validEvent, type LaunchEvent } from './reliability'

const now = 1_800_000_000_000
const id = (n: number) => `00000000-0000-4000-8000-${n.toString(16).padStart(12, '0')}`
const event = (over: Partial<LaunchEvent> = {}): LaunchEvent => ({
  event_id: id(1), observation_id: id(2), installation_id: id(3), kind: 'start', occurred_at: now,
  platform: 'windows', app_version: '1.0.1', build_id: '1442', channel: 'release', os_major: 10,
  device_family: 'windows_pc', observation_started_at: over.occurred_at ?? now, ...over,
})

describe('очередь статистики запусков', () => {
  it('при отказе не восстанавливает и не принимает события', () => {
    const queue = emptyQueue()
    expect(enqueue(queue, event(), false, now)).toBe(false)
    expect(parseQueue(JSON.stringify({ v: 1, identity: { build_id: '1442', installation_id: id(3), created_at: now }, events: [event()] }), false, now)).toEqual(emptyQueue())
  })
  it('отбрасывает личные и лишние поля, не считает неизвестный исход успешным', () => {
    expect(validEvent({ ...event(), path: 'C:/private' }, now)).toBe(false)
    expect(validEvent({ ...event(), kind: 'crash', category: 'native', fingerprint: 'a'.repeat(64) }, now)).toBe(true)
    expect(validEvent({ ...event(), kind: 'crash', category: 'native', fingerprint: 'C:/private' }, now)).toBe(false)
    expect(validEvent({ ...event(), kind: 'clean', category: 'native' }, now)).toBe(false)
    const queue = parseQueue(JSON.stringify({ v: 1, events: [event()] }), true, now)
    expect(queue.events.map((e) => e.kind)).toEqual(['start'])
  })
  it('ограничивает размер, время и дубли при восстановлении и добавлении', () => {
    const queue = emptyQueue()
    for (let i = 1; i <= MAX_EVENTS + 2; i++) expect(enqueue(queue, event({ event_id: id(i) }), true, now)).toBe(true)
    expect(queue.events).toHaveLength(MAX_EVENTS)
    expect(enqueue(queue, event({ event_id: id(MAX_EVENTS + 2) }), true, now)).toBe(false)
    const bad = event({ event_id: id(999), occurred_at: now - MAX_AGE_MS - 1 })
    const restored = parseQueue(JSON.stringify({ v: 1, events: [...queue.events, queue.events[0], bad] }), true, now)
    expect(restored.events).toHaveLength(MAX_EVENTS)
    expect(restored.events.some((e) => e.event_id === bad.event_id)).toBe(false)
  })
  it('принимает только версии из двух–четырёх числовых частей длиной до девяти цифр', () => {
    for (const app_version of ['1.0', '1.0.1', '123456789.0.0.1']) expect(validEvent(event({ app_version }), now)).toBe(true)
    for (const app_version of ['1', '1.0.0.0.0', '1234567890.1', '1.0-beta', '1..0']) expect(validEvent(event({ app_version }), now)).toBe(false)
  })
  it('проверяет время начала наблюдения и семидневную границу', () => {
    const crash = { kind: 'crash' as const, category: 'native' as const, fingerprint: 'a'.repeat(64) }
    expect(validEvent(event({ ...crash, observation_started_at: now - 7 * 86400_000 }), now)).toBe(true)
    expect(validEvent(event({ ...crash, observation_started_at: now - 7 * 86400_000 - 1 }), now)).toBe(false)
    expect(validEvent(event({ ...crash, observation_started_at: now + 1 }), now)).toBe(false)
    expect(validEvent(event({ observation_started_at: now - 1 }), now)).toBe(false)
    const old = { ...event() } as Record<string, unknown>; delete old.observation_started_at
    expect(validEvent(old, now)).toBe(false)
  })
  it('псевдоним действует только для сборки и не более 14 дней', () => {
    const queue = emptyQueue()
    const first = identityFor(queue, '1442', now, () => id(1))!
    expect(identityFor(queue, '1442', now + 1, () => id(2))).toEqual(first)
    expect(identityFor(queue, '1443', now + 2, () => id(2))?.installation_id).toBe(id(2))
    expect(identityFor(queue, '1443', now + 2 + MAX_AGE_MS, () => id(3))?.installation_id).toBe(id(3))
    expect(identityFor(queue, 'local', now, () => id(4))).toBeNull()
  })
  it('подтверждение удаляет только отправленные события', () => {
    const queue = emptyQueue()
    enqueue(queue, event(), true, now)
    enqueue(queue, event({ event_id: id(4) }), true, now)
    acknowledge(queue, [id(1)])
    expect(queue.events.map((e) => e.event_id)).toEqual([id(4)])
  })
  it('отклоняет повреждённое и устаревшее хранилище', () => {
    for (const raw of ['{', '{"v":2,"events":[]}', 'x'.repeat(200_001)]) expect(parseQueue(raw, true, now)).toEqual(emptyQueue())
    expect(validEvent(event({ occurred_at: now + 3_600_001 }), now)).toBe(false)
    expect(validEvent(event({ installation_id: 'AAAAAAAA-0000-4000-8000-000000000001' }), now)).toBe(false)
  })
})
