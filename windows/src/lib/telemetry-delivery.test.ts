import { afterEach, expect, it, vi } from 'vitest'
import { telemetry } from './telemetry.svelte'

const wire = vi.hoisted(() => ({
  send: vi.fn(), write: vi.fn(async () => {}), offline: { on: false },
}))
vi.mock('@tauri-apps/api/core', () => ({ invoke: wire.send }))
vi.mock('@tauri-apps/api/app', () => ({ getVersion: async () => '1' }))
vi.mock('./api', () => ({ api: { setSetting: wire.write } }))
vi.mock('./tauri', () => ({ isTauri: true }))
vi.mock('./account.svelte', () => ({ account: { signedIn: true } }))
vi.mock('./offline.svelte', () => ({ offline: wire.offline }))
vi.mock('./settings.svelte', () => ({
  settings: { loaded: true, loadFailed: false, get: (k: string) => k === 'privacy.improve_mix' },
}))

afterEach(() => {
  telemetry.wipe()
  wire.offline.on = false
  wire.send.mockReset()
  wire.write.mockClear()
  vi.useRealTimers()
})

it.each(['offline', 'revoke', 'retry'])('две сводки, после первого запроса %s', async (event) => {
  vi.useFakeTimers()
  vi.setSystemTime(new Date(2026, 11, 13, 12))
  for (const day of ['2026-12-11', '2026-12-12']) telemetry.mixServed('own', 1, day)
  wire.send.mockImplementationOnce(async () => {
    if (event === 'offline') wire.offline.on = true
    if (event === 'revoke') {
      telemetry.wipe()
      telemetry.mixServed('own', 2, '2026-12-11')
    }
    if (event === 'retry') throw new Error('network')
    return 'sent'
  }).mockResolvedValue('sent')
  await telemetry.flush()
  expect(wire.send).toHaveBeenCalledTimes(1)
  wire.offline.on = false
  await telemetry.flush()
  await telemetry.flush()
  const bodies = wire.send.mock.calls.map(([, args]) => args.body)
  expect(bodies.map(b => b.day.slice(-2))).toEqual(
    event === 'revoke' ? ['11', '11'] : event === 'offline' ? ['11', '12'] : ['11', '11', '12'])
  if (event === 'retry') expect(bodies[0]).toEqual(bodies[1])
  if (event === 'revoke') expect(bodies[1].mix.modes.own.served).toBe(2)
})
