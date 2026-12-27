import { beforeEach, describe, expect, it, vi } from 'vitest'

const api = vi.hoisted(() => ({ autostartEnabled: vi.fn(), setAutostart: vi.fn(), setSetting: vi.fn() }))
const mirror = vi.hoisted(() => vi.fn())
vi.mock('../../lib/api', () => ({ api }))
vi.mock('../../lib/settings.svelte', () => ({ settings: { mirror } }))
const { autostart } = await import('./autostart.svelte')

function deferred<T>() {
  let resolve!: (value: T) => void, reject!: (error: unknown) => void
  const promise = new Promise<T>((a,b) => { resolve=a; reject=b })
  return { promise, resolve, reject }
}

beforeEach(async () => {
  vi.resetAllMocks()
  api.autostartEnabled.mockResolvedValue(false)
  await autostart.read()
})

describe('device autostart confirmation', () => {
  it('only a boolean from the registry is authoritative; retry recovers', async () => {
    api.autostartEnabled.mockResolvedValueOnce(null).mockResolvedValueOnce(true)
    await autostart.read()
    expect(autostart.phase).toBe('read-error')
    await autostart.change(true)
    expect(api.setAutostart).not.toHaveBeenCalled()
    await autostart.read()
    expect(autostart.on).toBe(true)
  })

  it('an older read cannot replace the state of a reopened page', async () => {
    const slow = deferred<boolean>()
    api.autostartEnabled.mockReturnValueOnce(slow.promise).mockResolvedValueOnce(true)
    const old = autostart.read()
    await autostart.read()
    slow.resolve(false); await old
    expect(autostart.on).toBe(true)
  })

  it('does not save or replay a rejected Windows operation across page visits', async () => {
    const delayed = deferred<void>()
    api.setAutostart.mockReturnValueOnce(delayed.promise)
    const write = autostart.change(true)
    await autostart.read(); await autostart.change(true)
    expect(autostart.phase).toBe('saving')
    expect(api.setAutostart).toHaveBeenCalledTimes(1)
    expect(api.setSetting).not.toHaveBeenCalled()
    delayed.reject(new Error('synthetic')); await write
    expect(autostart.on).toBe(false)
    expect(autostart.phase).toBe('write-error')
    expect(mirror).not.toHaveBeenCalled()
    await autostart.change(true)
    expect(mirror).toHaveBeenCalledWith('system.autostart',true)
  })

  it('shows the actual Windows state after a partial registry write and retries the original intent', async () => {
    api.setAutostart.mockRejectedValueOnce('StartupApproved synthetic refusal')
    api.autostartEnabled.mockResolvedValue(true)
    await autostart.change(true)
    expect(autostart.phase).toBe('write-error')
    expect(autostart.on).toBe(true)
    expect(api.setSetting).not.toHaveBeenCalled()
    await autostart.read()
    expect(autostart.phase).toBe('write-error')
    await autostart.retryWrite()
    expect(api.setAutostart.mock.calls).toEqual([[true],[true]])
    expect(autostart.phase).toBe('ready')
    expect(mirror).toHaveBeenCalledWith('system.autostart',true)
  })

  it('keeps the toggle unavailable if even the post-failure read is denied', async () => {
    api.setAutostart.mockRejectedValueOnce('synthetic refusal')
    api.autostartEnabled.mockRejectedValueOnce('synthetic access denied')
    await autostart.change(true)
    expect(autostart.phase).toBe('read-error')
    await autostart.change(false)
    expect(api.setAutostart.mock.calls).toEqual([[true]])
    expect(api.setSetting).not.toHaveBeenCalled()
    await autostart.read()
    expect(autostart.phase).toBe('write-error')
    await autostart.retryWrite()
    expect(api.setAutostart.mock.calls).toEqual([[true],[true]])
    expect(autostart.phase).toBe('ready')
  })

  it('keeps the confirmed device result but does not mirror a failed database write', async () => {
    api.setSetting.mockRejectedValueOnce('synthetic')
    await autostart.change(true)
    expect(autostart.on).toBe(true)
    expect(autostart.phase).toBe('persist-error')
    expect(mirror).not.toHaveBeenCalled()
    await autostart.read()
    expect(autostart.phase).toBe('persist-error')
    api.autostartEnabled.mockResolvedValueOnce(true)
    await autostart.retrySave()
    expect(autostart.phase).toBe('ready')
    expect(api.setAutostart).toHaveBeenCalledTimes(1)
    expect(mirror).toHaveBeenCalledWith('system.autostart',true)
  })
})
