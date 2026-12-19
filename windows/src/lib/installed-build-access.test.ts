import { afterEach, describe, expect, it, vi } from 'vitest'
import { admitsInstalledBuild, InstalledBuildGate, type InstalledAccess, type InstalledAccessView } from './installed-build-access'

function deferred<T>() {
  let resolve!: (value: T) => void
  const promise = new Promise<T>(res => { resolve = res })
  return { promise, resolve }
}

const lease = (size = 3000): InstalledAccess => ({ kind: 'restricted', validForMs: size, validUntilMs: Date.now() + size })

function gate(request: () => Promise<InstalledAccess>) {
  let view: InstalledAccessView = { kind: 'checking' }
  const state = new InstalledBuildGate(request, (next) => { view = next }, Date.now)
  return { state, view: () => view, playable: () => admitsInstalledBuild(view) }
}

const settle = async () => { await Promise.resolve(); await Promise.resolve() }

afterEach(() => vi.useRealTimers())

describe('installed-build admission', () => {
  it('starts closed and keeps an exact native public verdict across later account changes', async () => {
    const request = vi.fn(async (): Promise<InstalledAccess> => ({ kind: 'public' }))
    const test = gate(request)
    test.state.refresh('guest')
    expect(test.playable()).toBe(false)
    await settle()
    expect(test.playable()).toBe(true)
    test.state.refresh('different')
    expect(request).toHaveBeenCalledTimes(1)
    expect(test.view().kind).toBe('public')
    test.state.dispose()
  })

  it('blocks on the subscription deadline while the account stays logged in and the server is unreachable', async () => {
    vi.useFakeTimers()
    const retry = deferred<InstalledAccess>()
    const request = vi.fn(() => retry.promise).mockImplementationOnce(async () => lease(3000))
    const test = gate(request)
    test.state.refresh('user')
    await settle()
    expect(test.playable()).toBe(true)
    await vi.advanceTimersByTimeAsync(2999)
    expect(test.playable()).toBe(true)
    await vi.advanceTimersByTimeAsync(1)
    expect(test.playable()).toBe(false)
    expect(test.view()).toEqual({ kind: 'denied', reason: 'access_denied' })
    expect(request).toHaveBeenCalledTimes(2)
    retry.resolve({ kind: 'unavailable' })
    await settle()
    expect(test.view().kind).toBe('unavailable')
    test.state.dispose()
  })

  it('drops the private lease immediately on a same-account new session and cannot restore it from an old result', async () => {
    const old = deferred<InstalledAccess>()
    const current = deferred<InstalledAccess>()
    const request = vi.fn(() => current.promise).mockImplementationOnce(async () => lease()).mockImplementationOnce(() => old.promise)
    const test = gate(request)
    test.state.refresh('1:user')
    await settle()
    expect(test.playable()).toBe(true)
    test.state.refresh('1:user')
    test.state.refresh('2:user')
    expect(test.playable()).toBe(false)
    old.resolve(lease())
    await settle()
    expect(test.playable()).toBe(false)
    current.resolve({ kind: 'denied', reason: 'access_denied' })
    await settle()
    expect(test.view()).toEqual({ kind: 'denied', reason: 'access_denied' })
    test.state.dispose()
  })

  it('rechecks foreground and respects an explicit deny before the old lease expires', async () => {
    const request = vi.fn(async (): Promise<InstalledAccess> => ({ kind: 'denied', reason: 'unpublished' })).mockImplementationOnce(async () => lease(90_000))
    const test = gate(request)
    test.state.refresh('signed-in')
    await settle()
    expect(test.playable()).toBe(true)
    test.state.refresh('signed-in')
    await settle()
    expect(test.playable()).toBe(false)
    test.state.dispose()
  })

  it('keeps only a prior same-session grant offline and expires it exactly once at the known cutoff', async () => {
    vi.useFakeTimers()
    const begin = Date.now()
    const request = vi.fn(async (): Promise<InstalledAccess> => ({ kind: 'offline' }))
      .mockImplementationOnce(async () => ({
        kind: 'restricted', validForMs: 120_000, validUntilMs: begin + 120_000,
        offlineUntilMs: begin + 720_000,
      }))
    const test = gate(request)
    test.state.refresh('session')
    await settle()
    await vi.advanceTimersByTimeAsync(719_999)
    expect(test.playable()).toBe(true)
    await vi.advanceTimersByTimeAsync(1)
    expect(test.playable()).toBe(false)
    test.state.refresh('another-session')
    await settle()
    expect(test.playable()).toBe(false)
    test.state.dispose()
  })

  it('treats a malformed online result as invalid, not as permission to use offline cache', async () => {
    const request = vi.fn(async (): Promise<InstalledAccess> => ({ kind: 'offline' }))
      .mockImplementationOnce(async () => ({
        kind: 'restricted', validForMs: 90_000, validUntilMs: Date.now() + 90_000,
        offlineUntilMs: Date.now() + 180_000,
      }))
      .mockImplementationOnce(async () => ({ kind: 'unavailable' }))
    const test = gate(request)
    test.state.refresh('session')
    await settle()
    expect(test.playable()).toBe(true)
    test.state.refresh('session')
    await settle()
    expect(test.playable()).toBe(false)
    test.state.refresh('session')
    await settle()
    expect(test.playable()).toBe(false)
    test.state.dispose()
  })

  it('caps even a longer reported offline window at one hour without refreshing it offline', async () => {
    vi.useFakeTimers()
    const start = Date.now()
    const request = vi.fn(async (): Promise<InstalledAccess> => ({ kind: 'offline' }))
      .mockImplementationOnce(async () => ({
        kind: 'restricted', validForMs: 90_000, validUntilMs: start + 90_000,
        offlineUntilMs: start + 7_200_000,
      }))
    const test = gate(request)
    test.state.refresh('session')
    await settle()
    await vi.advanceTimersByTimeAsync(3_599_999)
    expect(test.playable()).toBe(true)
    await vi.advanceTimersByTimeAsync(1)
    expect(test.playable()).toBe(false)
    test.state.dispose()
  })

  it('does not let a fresh session use a previous account session’s still-valid offline grant', async () => {
    const start = Date.now()
    const request = vi.fn(async (): Promise<InstalledAccess> => ({ kind: 'offline' }))
      .mockImplementationOnce(async () => ({
        kind: 'restricted', validForMs: 90_000, validUntilMs: start + 90_000,
        offlineUntilMs: start + 300_000,
      }))
    const test = gate(request)
    test.state.refresh('session-a')
    await settle()
    expect(test.playable()).toBe(true)
    test.state.refresh('session-b')
    await settle()
    expect(test.playable()).toBe(false)
    test.state.dispose()
  })

  it('does not open a restricted build from an expired/replayed verdict', async () => {
    const request = vi.fn(async (): Promise<InstalledAccess> => ({ kind: 'restricted', validForMs: 1, validUntilMs: Date.now() - 1 }))
    const test = gate(request)
    test.state.refresh('signed-in')
    await settle()
    expect(test.view().kind).toBe('unavailable')
    test.state.dispose()
  })
})
