import { afterEach, describe, expect, it, vi } from 'vitest'
import { profileRestoreMode, watchProfileV2Scope, type ProfileV2Overlay } from './settings-profile-v2-live'

const io = vi.hoisted(() => ({ invoke: vi.fn() }))
vi.mock('@tauri-apps/api/core', () => ({ invoke: io.invoke }))
vi.mock('@tauri-apps/api/event', () => ({ listen: async () => () => {} }))
vi.mock('./tauri', () => ({ isTauri: true }))

const runMicrotasks = async () => { await Promise.resolve(); await Promise.resolve(); await Promise.resolve() }
afterEach(() => { vi.useRealTimers(); vi.clearAllMocks() })

describe('profile startup from the local account status', () => {
  it('resolves a verified queue override without waiting for a slow /health probe', async () => {
    vi.useFakeTimers()
    let releaseHealth!: (reachable: boolean) => void
    const health = new Promise<boolean>(resolve => { releaseHealth = resolve })
    io.invoke.mockImplementation((cmd: string) => {
      if (cmd === 'account_status') return Promise.resolve({ server: 'https://sonar.invalid', signed_in: true, user: { id: 8 } })
      if (cmd === 'account_ping') return health
      throw new Error(`unexpected command ${cmd}`)
    })
    const { account } = await import('./account.svelte')
    let localReady!: () => void
    const accountReady = new Promise<void>(resolve => { localReady = resolve })
    let runtime: ProfileV2Overlay | undefined
    const load = vi.fn(async (): Promise<ProfileV2Overlay> => ({ scopeToken: 'confirmed', available: true, values: [['general.restore','queue']] }))
    const watch = watchProfileV2Scope({ accountReady, scopeEpoch: () => 1, onScopeChange: () => () => {},
      load, accept: value => { runtime = value },
    })
    const finished = vi.fn()
    const init = account.init(localReady).then(finished)
    try {
      await runMicrotasks()
      expect(load).toHaveBeenCalledTimes(1)
      await vi.advanceTimersByTimeAsync(1300)
      expect(finished).not.toHaveBeenCalled()
      expect(await watch.firstScope).toBe(true)
      expect(profileRestoreMode('none', runtime?.values[0]?.[1], !!runtime?.scopeToken)).toEqual({ mode:'queue', clearSnapshot:false })
    } finally { watch(); releaseHealth(false); await init }
  })
})
