import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { ImportProgress, ImportResult } from './import'

// Real sign-in, session revocation and route history; only I/O and non-import services are mocked.
const io = vi.hoisted(() => ({ invoke: vi.fn(), listen: vi.fn(), read: vi.fn(), cancel: vi.fn(), save: vi.fn() }))
vi.mock('@tauri-apps/api/core', () => ({ invoke: io.invoke }))
vi.mock('./api', () => ({ onImportProgress: io.listen, errorText: String,
  api: { importLink: io.read, importCancel: io.cancel, importCreate: io.save } }))
vi.mock('./actions', () => ({ action: () => {} }))
vi.mock('./i18n.svelte', () => ({ t: (s: string) => s }))
vi.mock('./library.svelte', () => ({ library: { roomForPlaylist: () => true } }))
vi.mock('./my-subscription.svelte', () => ({ myQuotasOn: () => false, mySubscription: () => ({ unlimited: true }) }))
vi.mock('./free-test.svelte', () => ({ freeTest: { sync: () => {} } }))
vi.mock('./settings.svelte', () => ({ settings: { get: () => [], set: () => {} } }))
vi.mock('./offline.svelte', () => ({ offline: { on: false } }))
vi.mock('./share', () => ({ clearShareCodes: () => {} }))
const { account } = await import('./account.svelte')
const { importJob, openImport } = await import('./import.svelte')
const { router } = await import('../app/router.svelte')

function deferred<T>() {
  let resolve!: (v: T) => void
  let reject!: (e: Error) => void
  const promise = new Promise<T>((res, rej) => { resolve = res; reject = rej })
  return { promise, resolve, reject }
}
const result = (title: string): ImportResult => ({ head: { service: 'sc', title, source: 'scpl:12', album: false, owner: '', total: 0, cover_url: null }, tracks: [], steps: [] })
let uid = 'A'
const enter = async (id: string) => { uid = id; await account.login(id, 'test') }

beforeEach(async () => {
  io.invoke.mockImplementation(async (cmd: string) => ['account_login','account_me'].includes(cmd) ? { id: uid, username: uid, display_name: uid } : undefined)
  io.cancel.mockResolvedValue(undefined)
  io.listen.mockReturnValue({ ready: Promise.resolve(), off: vi.fn() })
  await enter('A')
})
afterEach(() => { vi.clearAllMocks(); importJob.reset() })

describe('account boundary of a playlist import', () => {
  it('logout before listener registration does not start the old request in the new session', async () => {
    const ready = deferred<void>()
    io.listen.mockReturnValueOnce({ ready: ready.promise, off: vi.fn() })
    openImport('private-A')
    const old = importJob.start('private-A')
    await account.logout()
    await enter('B')
    ready.resolve()
    await old
    expect(io.read).not.toHaveBeenCalled()
    expect(io.cancel).not.toHaveBeenCalled()
    expect(importJob.link).toBeNull()
    expect(router.page).toBe('library')
  })

  it('late progress, result and finally cannot touch a new import after A → B → A', async () => {
    const oldResult = deferred<ImportResult>(), freshResult = deferred<ImportResult>()
    const started = deferred<string>(), freshStarted = deferred<void>()
    io.read.mockImplementationOnce((_: string, job: string) => { started.resolve(job); return oldResult.promise })
      .mockImplementationOnce(() => { freshStarted.resolve(); return freshResult.promise })
    const old = importJob.start('same')
    const id = await started.promise
    const oldListener: (ev: ImportProgress) => void = io.listen.mock.calls[0][0]
    await enter('B'); await enter('A')
    expect(io.cancel).toHaveBeenCalledWith(id)
    const fresh = importJob.start('same')
    await freshStarted.promise
    oldListener({ kind: 'head', job: id, head: result('OLD').head, tracks: [] })
    oldResult.resolve(result('OLD')); await old
    expect(importJob.state.head).toBeNull()
    expect(importJob.running).toBe(true)
    freshResult.resolve(result('NEW')); await fresh
    expect(importJob.state.head?.title).toBe('NEW')
    await account.refresh()
    expect(importJob.state.head?.title).toBe('NEW')
  })

  it.each([true, false])('late save success/failure ignored after revoked session (%s)', async (success) => {
    const save = deferred<{ name: string }>()
    io.save.mockReturnValue(save.promise)
    io.read.mockResolvedValue(result('PRIVATE'))
    await importJob.start('old')
    const pending = importJob.create('PRIVATE')
    io.invoke.mockRejectedValueOnce('signed_out')
    await account.refresh()
    await enter('A')
    if (success) save.resolve({ name: 'PRIVATE' }); else save.reject(new Error('PRIVATE'))
    await expect(pending).resolves.toBeNull()
    expect(importJob.saved).toBeNull()
    expect(importJob.capped).toBeNull()
    expect(importJob.link).toBeNull()
  })

  it('clears only import routes from both back and forward history', async () => {
    router.go('home'); openImport('private-1'); router.go('search'); openImport('private-2')
    router.back()
    await enter('B')
    expect(router.page).toBe('search')
    expect(router.canGoForward).toBe(false)
    router.back()
    expect(router.page).toBe('home')
  })
})
