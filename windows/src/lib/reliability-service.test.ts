import { describe, expect, it } from 'vitest'
import { ReliabilityService, type ReliabilityDriver } from './reliability-service'
import type { LaunchEvent } from './reliability'

const metadata = { app_version: '1.0.1', build_id: '1442', channel: 'release' as const, os_major: 10 }
function harness() {
  let now = 1_800_000_000_000, n = 0, enabled = true, online = true, raw = ''
  const sent: LaunchEvent[][] = []
  const driver: ReliabilityDriver = {
    now: () => now, uuid: () => `00000000-0000-4000-8000-${(++n).toString(16).padStart(12, '0')}`,
    consent: () => enabled, online: () => online,
    save: async (value) => { raw = value }, send: async (body) => { sent.push(body.events); return 'sent' },
  }
  return { driver, sent, raw: () => raw, enable: (v: boolean) => { enabled = v },
    online: (v: boolean) => { online = v }, tick: (ms = 1_000) => { now += ms }, now: () => now }
}

describe('служба наблюдений запуска', () => {
  it('нет согласия: не сохраняет и не отправляет', async () => {
    const h = harness(); h.enable(false)
    const service = new ReliabilityService(h.driver)
    await service.start('{"private":"secret"}', metadata, null)
    await service.flush()
    expect(h.raw()).toBe('')
    expect(h.sent).toEqual([])
  })
  it('офлайн копит; при повторном запуске без маркера исход неизвестен', async () => {
    const h = harness(); h.online(false)
    await new ReliabilityService(h.driver).start('', metadata, null)
    const saved = h.raw(); h.tick()
    const service = new ReliabilityService(h.driver)
    await service.start(saved, metadata, null)
    await service.flush(); expect(h.sent).toEqual([])
    h.online(true); await service.flush()
    expect(h.sent[0].map((e) => e.kind)).toEqual(['start', 'start'])
    expect(JSON.parse(h.raw()).queue.events).toEqual([])
  })
  it('подтверждённый сбой относится к предыдущему наблюдению, журнал не копируется', async () => {
    const h = harness(); const first = new ReliabilityService(h.driver)
    await first.start('', metadata, null)
    const previous = JSON.parse(h.raw()).active.observation_id; h.tick()
    const second = new ReliabilityService(h.driver)
    await second.start(h.raw(), metadata, { kind: 'crash', observation_id: previous, occurred_at: h.now(), category: 'native', fingerprint: 'a'.repeat(64) })
    await second.flush()
    const crash = h.sent[0].find((e) => e.kind === 'crash')!
    expect(crash.observation_id).toBe(previous)
    expect(crash.fingerprint).toBe('a'.repeat(64))
    expect(Object.keys(crash)).not.toContain('log')
  })
  it('обрыв соединения не стирает очередь; отзыв согласия стирает', async () => {
    const h = harness(); const service = new ReliabilityService(h.driver)
    await service.start('', metadata, null)
    h.driver.send = async () => { throw new Error('offline') }
    await expect(service.flush()).rejects.toThrow('offline')
    expect(JSON.parse(h.raw()).queue.events).toHaveLength(1)
    h.enable(false); await service.clear()
    expect(h.raw()).toBe('')
  })
  it('отложенный перезапуск сохраняет время подтверждённого исхода', async () => {
    const h = harness()
    await new ReliabilityService(h.driver).start('', metadata, null)
    const old = JSON.parse(h.raw()).active
    const previous = old.observation_id
    h.tick(2_000); const crashed = h.now(); h.tick(2 * 86400_000)
    const service = new ReliabilityService(h.driver)
    await service.start(h.raw(), metadata, { kind: 'crash', observation_id: previous, occurred_at: crashed, category: 'native', fingerprint: 'a'.repeat(64) })
    await service.flush()
    expect(h.sent[0].find((e) => e.kind === 'crash')?.occurred_at).toBe(crashed)
    expect(h.sent[0].find((e) => e.kind === 'crash')?.observation_started_at).toBe(old.occurred_at)
    expect(h.sent[0].find((e) => e.kind === 'start')?.observation_started_at).toBe(old.occurred_at)
  })
  it('запуск старше недели остаётся неизвестным и не мешает свежему', async () => {
    const h = harness()
    await new ReliabilityService(h.driver).start('', metadata, null)
    const previous = JSON.parse(h.raw()).active.observation_id
    h.tick(8 * 86400_000)
    const service = new ReliabilityService(h.driver)
    await service.start(h.raw(), metadata, { kind: 'crash', observation_id: previous, occurred_at: h.now(), category: 'native', fingerprint: 'a'.repeat(64) })
    await service.flush()
    expect(h.sent[0].map((e) => e.kind)).toEqual(['start', 'start'])
  })
  it('постоянный отказ одной записи не блокирует свежую', async () => {
    const h = harness()
    await new ReliabilityService(h.driver).start('', metadata, null)
    const first = JSON.parse(h.raw()).active.event_id
    h.tick()
    const service = new ReliabilityService(h.driver)
    await service.start(h.raw(), metadata, null)
    const accepted: string[] = []
    h.driver.send = async (body) => {
      if (body.events.some((e) => e.event_id === first)) return 'rejected'
      accepted.push(...body.events.map((e) => e.event_id))
      return 'sent'
    }
    await service.flush()
    expect(accepted).toHaveLength(1)
    expect(accepted).not.toContain(first)
    expect(JSON.parse(h.raw()).queue.events).toEqual([])
  })
  it('отзыв во время запроса не воскрешает снимок', async () => {
    const h = harness(); const service = new ReliabilityService(h.driver)
    await service.start('', metadata, null)
    let release!: () => void
    const pending = new Promise<'sent'>((resolve) => { release = () => resolve('sent') })
    h.driver.send = () => pending
    const sending = service.flush()
    await Promise.resolve(); await Promise.resolve()
    h.enable(false); await service.clear(); release(); await sending
    expect(h.raw()).toBe('')
  })
})
