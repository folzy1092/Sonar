import { describe, expect, it } from 'vitest'
import { ReliabilityService, type PreviousLaunch, type ReliabilityDriver, type SendResult } from './reliability-service'
import type { LaunchEvent } from './reliability'

const metadata = { app_version: '1.0.1', build_id: '1442', channel: 'release' as const, os_major: 11 }
const DAY = 86_400_000
const FP = 'a'.repeat(64)

function harness() {
  let now = 1_800_000_000_000, n = 0, enabled = true, online = true, raw = ''
  const sent: LaunchEvent[][] = []
  const begun: Array<{ id: string; at: number }> = []
  const log: string[] = []
  const driver: ReliabilityDriver = {
    now: () => now, uuid: () => `00000000-0000-4000-8000-${(++n).toString(16).padStart(12, '0')}`,
    consent: () => enabled, online: () => online,
    save: async (value) => { raw = value; log.push('save') },
    send: async (body): Promise<SendResult> => { sent.push(body.events); return { status: 'sent', rejected: [] } },
    begin: async (id, at) => { begun.push({ id, at }); log.push('begin') },
  }
  return { driver, sent, begun, log, raw: () => raw, enable: (v: boolean) => { enabled = v },
    online: (v: boolean) => { online = v }, tick: (ms = 1_000) => { now += ms }, now: () => now,
    saved: () => JSON.parse(raw) as { queue: { v: number; events: LaunchEvent[] }; active: LaunchEvent | null } }
}
type Harness = ReturnType<typeof harness>

/** Запуск прошлого процесса: старт сохранён, наблюдение открыто. Возвращает маркер, как его отдал бы Rust. */
async function priorLaunch(h: Harness, outcome: PreviousLaunch['outcome'] = null): Promise<PreviousLaunch> {
  await new ReliabilityService(h.driver).start('', metadata, null)
  const active = h.saved().active!
  return { observation_id: active.observation_id, started_at: active.observation_started_at, outcome }
}

describe('служба наблюдений запуска', () => {
  it('нет согласия: ничего не собирает, очередь стирает, маркер не пишет', async () => {
    const h = harness(); h.enable(false)
    const service = new ReliabilityService(h.driver)
    await service.start('{"queue":{"v":2,"events":[]},"private":"secret"}', metadata, null)
    await service.flush()
    expect(h.raw()).toBe('')
    expect(h.begun).toEqual([])
    expect(h.sent).toEqual([])
  })
  it('локальная сборка (нет build_id): ничего не собирает и не шлёт', async () => {
    const h = harness()
    const service = new ReliabilityService(h.driver)
    await service.start('', null, null)
    await service.flush()
    expect(h.raw()).toBe('')
    expect(h.begun).toEqual([])
    expect(h.sent).toEqual([])
  })
  it('старт: событие без идентификатора установки, затем снимок, затем маркер', async () => {
    const h = harness()
    await new ReliabilityService(h.driver).start('', metadata, null)
    const { queue, active } = h.saved()
    expect(queue.v).toBe(2)
    expect(queue.events).toHaveLength(1)
    const start = queue.events[0]
    expect(start).toMatchObject({ kind: 'start', platform: 'windows', device_family: 'windows_pc', build_id: '1442', channel: 'release', os_major: 11 })
    expect(Object.keys(start)).not.toContain('installation_id')
    expect(start.occurred_at).toBe(start.observation_started_at)
    expect(active).toEqual(start)
    expect(h.begun).toEqual([{ id: start.observation_id, at: start.occurred_at }])
    expect(h.log).toEqual(['save', 'begin'])
  })
  it('сбой записи маркера не стирает очередь', async () => {
    const h = harness()
    h.driver.begin = async () => { throw new Error('write_failed') }
    await new ReliabilityService(h.driver).start('', metadata, null)
    expect(h.saved().queue.events).toHaveLength(1)
  })
  it('previous с исходом crash: событие сбоя того же наблюдения, время и отпечаток из маркера', async () => {
    const h = harness()
    const previous = await priorLaunch(h)
    const startedAt = previous.started_at
    h.tick(2_000)
    const crashAt = h.now(); h.tick(5_000)
    const service = new ReliabilityService(h.driver)
    await service.start(h.raw(), metadata, { ...previous, outcome: { kind: 'crash', occurred_at: crashAt, category: 'native', fingerprint: FP } })
    const events = h.saved().queue.events
    expect(events.map((e) => e.kind)).toEqual(['start', 'crash', 'start'])
    const crash = events[1]
    expect(crash).toMatchObject({ observation_id: previous.observation_id, occurred_at: crashAt, observation_started_at: startedAt, category: 'native', fingerprint: FP })
    expect(events[2].observation_id).not.toBe(previous.observation_id)
    expect(h.saved().active).toEqual(events[2])
  })
  it('previous с исходом clean: событие без категории и отпечатка', async () => {
    const h = harness()
    const previous = await priorLaunch(h)
    h.tick(3_000)
    await new ReliabilityService(h.driver).start(h.raw(), metadata, { ...previous, outcome: { kind: 'clean', occurred_at: h.now() - 1_000 } })
    const clean = h.saved().queue.events.find((e) => e.kind === 'clean')!
    expect(clean.observation_id).toBe(previous.observation_id)
    expect(Object.keys(clean)).not.toContain('category')
    expect(Object.keys(clean)).not.toContain('fingerprint')
  })
  it('исход берёт старт из очереди, если открытого наблюдения в снимке нет', async () => {
    const h = harness()
    const previous = await priorLaunch(h)
    h.tick(3_000)
    const snapshot = JSON.stringify({ queue: h.saved().queue, active: null })
    await new ReliabilityService(h.driver).start(snapshot, metadata, { ...previous, outcome: { kind: 'clean', occurred_at: h.now() - 1_000 } })
    expect(h.saved().queue.events.map((e) => e.kind)).toEqual(['start', 'clean', 'start'])
  })
  it('исход без своего старта не ставится', async () => {
    const h = harness()
    const previous = await priorLaunch(h)
    h.tick(1_000)
    const orphan = { ...previous, observation_id: '00000000-0000-4000-8000-0000000000ff' }
    await new ReliabilityService(h.driver).start(h.raw(), metadata, { ...orphan, outcome: { kind: 'clean', occurred_at: h.now() } })
    expect(h.saved().queue.events.map((e) => e.kind)).toEqual(['start', 'start'])
  })
  it('исход с другим временем старта в маркере не ставится', async () => {
    const h = harness()
    const previous = await priorLaunch(h)
    h.tick(1_000)
    await new ReliabilityService(h.driver).start(h.raw(), metadata, { ...previous, started_at: previous.started_at + 1, outcome: { kind: 'clean', occurred_at: h.now() } })
    expect(h.saved().queue.events.map((e) => e.kind)).toEqual(['start', 'start'])
  })
  it('previous без исхода: остаётся только старт, исход неизвестен', async () => {
    const h = harness()
    const previous = await priorLaunch(h)
    h.tick(1_000)
    await new ReliabilityService(h.driver).start(h.raw(), metadata, previous)
    expect(h.saved().queue.events.map((e) => e.kind)).toEqual(['start', 'start'])
  })
  it('исход через 7 суток после старта не принимается, свежий старт ставится (старый старт остаётся без исхода)', async () => {
    const h = harness()
    const previous = await priorLaunch(h)
    h.tick(7 * DAY + 1)
    await new ReliabilityService(h.driver).start(h.raw(), metadata, { ...previous, outcome: { kind: 'crash', occurred_at: h.now(), category: 'native', fingerprint: FP } })
    expect(h.saved().queue.events.map((e) => e.kind)).toEqual(['start', 'start'])
  })
  it('открытое наблюдение держится до 7 суток: поздний исход принимается', async () => {
    const h = harness()
    const previous = await priorLaunch(h)
    h.tick(2_000); const crashed = h.now(); h.tick(2 * DAY)
    await new ReliabilityService(h.driver).start(h.raw(), metadata, { ...previous, outcome: { kind: 'crash', occurred_at: crashed, category: 'fatal', fingerprint: FP } })
    expect(h.saved().queue.events.find((e) => e.kind === 'crash')?.occurred_at).toBe(crashed)
  })
  it('очередь старой версии (v1) и снимок с идентификатором установки отбрасываются', async () => {
    const h = harness()
    const old = { ...(await priorLaunch(h)), x: 1 }
    const v1 = JSON.stringify({ queue: { v: 1, identity: null, events: [{ event_id: old.observation_id, installation_id: 'x' }] }, active: { installation_id: 'x' } })
    await new ReliabilityService(h.driver).start(v1, metadata, null)
    expect(h.saved().queue.events).toHaveLength(1)
  })
  it('офлайн копит; при онлайне уходит одной пачкой и очередь пустеет', async () => {
    const h = harness(); h.online(false)
    const service = new ReliabilityService(h.driver)
    await service.start('', metadata, null)
    expect(h.begun).toHaveLength(1) // наблюдение началось без входа и сети
    await service.flush(); expect(h.sent).toEqual([])
    h.online(true); await service.flush()
    expect(h.sent).toHaveLength(1)
    expect(h.sent[0].map((e) => e.kind)).toEqual(['start'])
    expect(h.saved().queue.events).toEqual([])
    expect(h.saved().active).not.toBeNull()
  })
  it('ответ sent снимает всю пачку, включая rejected', async () => {
    const h = harness()
    const previous = await priorLaunch(h)
    h.tick(1_000)
    const service = new ReliabilityService(h.driver)
    await service.start(h.raw(), metadata, { ...previous, outcome: { kind: 'clean', occurred_at: h.now() } })
    h.driver.send = async (body) => { h.sent.push(body.events); return { status: 'sent', rejected: [body.events[0].event_id] } }
    await service.flush()
    expect(h.sent[0]).toHaveLength(3)
    expect(h.saved().queue.events).toEqual([])
  })
  it('ответ rejected выбрасывает пачку целиком, без деления', async () => {
    const h = harness()
    const previous = await priorLaunch(h)
    h.tick(1_000)
    const service = new ReliabilityService(h.driver)
    await service.start(h.raw(), metadata, { ...previous, outcome: { kind: 'clean', occurred_at: h.now() } })
    let calls = 0
    h.driver.send = async () => { calls++; return { status: 'rejected' } }
    await service.flush()
    expect(calls).toBe(1)
    expect(h.saved().queue.events).toEqual([])
  })
  it('ошибка отправки держит события и пробрасывается', async () => {
    const h = harness(); const service = new ReliabilityService(h.driver)
    await service.start('', metadata, null)
    h.driver.send = async () => { throw new Error('429') }
    await expect(service.flush()).rejects.toThrow('429')
    expect(h.saved().queue.events).toHaveLength(1)
    h.driver.send = async (body) => { h.sent.push(body.events); return { status: 'sent', rejected: [] } }
    await service.flush()
    expect(h.sent).toHaveLength(1)
    expect(h.saved().queue.events).toEqual([])
  })
  it('большая очередь уходит пачками не больше 50', async () => {
    const h = harness()
    const service = new ReliabilityService(h.driver)
    await service.start('', metadata, null)
    const events: LaunchEvent[] = Array.from({ length: 79 }, (_, i) => ({
      ...h.saved().queue.events[0], event_id: `00000000-0000-4000-8000-${(0x9000 + i).toString(16).padStart(12, '0')}`,
      observation_id: `00000000-0000-4000-8000-${(0xa000 + i).toString(16).padStart(12, '0')}`,
    }))
    const next = new ReliabilityService(h.driver)
    await next.start(JSON.stringify({ queue: { v: 2, events }, active: null }), metadata, null)
    await next.flush()
    expect(h.sent.map((b) => b.length)).toEqual([50, 30])
    expect(h.saved().queue.events).toEqual([])
  })
  it('отзыв согласия стирает очередь сразу и останавливает отправку', async () => {
    const h = harness(); const service = new ReliabilityService(h.driver)
    await service.start('', metadata, null)
    h.enable(false); await service.clear()
    expect(h.raw()).toBe('')
    await service.flush()
    expect(h.sent).toEqual([])
  })
  it('отзыв во время запроса не воскрешает снимок', async () => {
    const h = harness(); const service = new ReliabilityService(h.driver)
    await service.start('', metadata, null)
    let release!: () => void
    const pending = new Promise<SendResult>((resolve) => { release = () => resolve({ status: 'sent', rejected: [] }) })
    h.driver.send = () => pending
    const sending = service.flush()
    await Promise.resolve(); await Promise.resolve()
    h.enable(false); await service.clear(); release(); await sending
    expect(h.raw()).toBe('')
  })
})
