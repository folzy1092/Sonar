import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { ImportProgress, ImportResult } from './import'

// Real sign-in, session revocation and route history; only I/O and non-import services are mocked.
const io = vi.hoisted(() => ({ stamp: 'entry-1', quota: false, playlist: vi.fn(), preview: vi.fn(), issue: vi.fn(), invoke: vi.fn(), listen: vi.fn(), read: vi.fn(), retry: vi.fn(), cancel: vi.fn(), save: vi.fn() }))
vi.mock('@tauri-apps/api/core', () => ({ invoke: io.invoke }))
vi.mock('./api', () => ({ onImportProgress: io.listen, errorText: String,
  api: { playlist: io.playlist, importPreview: io.preview, importLink: io.read, importRetry: io.retry, importCancel: io.cancel, importCreate: io.save } }))
vi.mock('./actions', () => ({ action: () => {} }))
vi.mock('./i18n.svelte', () => ({ t: (s: string) => s }))
vi.mock('./library.svelte', () => ({ library: { additionIssue: io.issue, roomForPlaylist: () => true } }))
vi.mock('./my-subscription.svelte', () => ({ myQuotasOn: () => io.quota, mySubscription: () => ({ unlimited: !io.quota }) }))
vi.mock('./free-test.svelte', () => ({ freeTest: { sync: () => {} } }))
vi.mock('./settings.svelte', () => ({ settings: { changeLibrary: async () => {}, verifiedProfileStamp: () => io.stamp, get: () => [], set: () => {} } }))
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
  io.quota = false
  io.stamp = 'entry-1'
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

  it('отмена и продолжение того же снимка не повторяют готовые строки, даже при равных ref', async () => {
    const first = deferred<ImportResult>(), started = deferred<string>()
    io.read.mockImplementationOnce((_: string, job: string) => { started.resolve(job); return first.promise })
    const pending = importJob.start('same')
    const job = await started.promise
    const listener: (ev: ImportProgress) => void = io.listen.mock.calls[0][0]
    const t = { ref: 'sc:3', title: 'A' } as ImportResult['tracks'][number]
    const head = result('snapshot').head
    listener({ kind: 'head', job, head, tracks: [t, t, t] })
    listener({ kind: 'step', job, step: { index: 1, status: 'kept', track: t } })
    importJob.stop()
    expect(io.cancel).toHaveBeenCalledWith(job)
    io.retry.mockResolvedValueOnce([2, 0].map(index => ({ index, status: 'kept', track: t })))
    await importJob.resume()
    first.resolve(result('late')); await pending
    expect(io.read).toHaveBeenCalledOnce()
    expect(io.retry).toHaveBeenCalledWith(expect.not.stringMatching(new RegExp('^' + job + '$')), 'entry-1', [[0, t], [2, t]])
    expect(importJob.state.steps.map(x => x?.index)).toEqual([0, 1, 2])
    expect(importJob.state.head?.title).toBe('snapshot')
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

describe('остановленный и повторный импорт', () => {
  const track = { ref: 'sc:11', title: 'Песня', artist: 'Артист', artists: [], album: null, duration_ms: 120000,
    cover_url: null, url: null, explicit: false, available: true }
  const draft: ImportResult = { head: { ...result('Черновик').head, total: 2 },
    tracks: [track, { ...track, ref: 'sc:12' }], steps: [{ index: 0, status: 'kept', track }] }

  it.each([true, false])('после остановки сохраняет видимый результат и игнорирует запоздалый ответ (%s)', async (success) => {
    const pending = deferred<ImportResult>()
    const started = deferred<string>()
    io.read.mockImplementationOnce((_: string, job: string) => { started.resolve(job); return pending.promise })
    const request = importJob.start('source')
    const job = await started.promise
    const progress: (ev: ImportProgress) => void = io.listen.mock.calls[0][0]
    progress({ kind: 'head', job, head: draft.head, tracks: draft.tracks })
    progress({ kind: 'step', job, step: draft.steps[0] })
    importJob.stop()
    expect(io.cancel).toHaveBeenCalledWith(job)
    progress({ kind: 'head', job, head: result('Позднее событие').head, tracks: [] })
    if (success) pending.resolve(result('Поздний ответ'))
    else pending.reject(new Error('Отменён'))
    await request
    expect(importJob.state.head?.title).toBe('Черновик')
    expect(importJob.state.steps).toEqual([draft.steps[0], null])
    expect(importJob.error).toBeNull()
    expect(importJob.running).toBe(false)
  })

  it('T15. Смена тарифа после проверки импорта сохраняет черновик и не пишет в полный список', async () => {
    io.read.mockResolvedValueOnce(draft)
    await importJob.start('source')
    io.preview.mockResolvedValueOnce({ stamp: 'full', playlist: 'pl_q', added: [0] })
    await importJob.preview()
    io.quota = true
    const target = { id: 'pl_q', track_count: 500 }
    io.playlist.mockResolvedValueOnce(target)
    io.issue.mockReturnValueOnce('Недостаточно места')
    await expect(importJob.create('Список')).rejects.toThrow('Недостаточно места')
    expect(io.issue).toHaveBeenCalledWith(target, 1)
    expect(io.save).not.toHaveBeenCalled()
    expect(importJob.state.head).toEqual(draft.head)
    expect(importJob.review).toBeNull()
  })

  it('повторное открытие того же черновика во время сохранения не создаёт второй плейлист', async () => {
    io.read.mockResolvedValueOnce(draft)
    await importJob.start('source')
    const save = deferred<{ name: string }>()
    io.save.mockReturnValue(save.promise)
    const first = importJob.create('Список')
    await importJob.start('source')
    const second = importJob.create('Список')
    save.resolve({ name: 'Список' })
    await Promise.all([first, second])
    expect(io.save).toHaveBeenCalledWith('Список', draft.head.source, [track], 'entry-1')
    expect(io.save).toHaveBeenCalledTimes(1)
    expect(importJob.saved?.name).toBe('Список')
  })

  it('не заменяет поколение входа черновика при запоздалом обновлении профиля', async () => {
    io.read.mockResolvedValueOnce(draft)
    await importJob.start('source')
    io.stamp = 'entry-2'
    io.save.mockRejectedValueOnce(new Error('Смена аккаунта'))
    await expect(importJob.create('Список')).rejects.toThrow('Смена аккаунта')
    expect(io.save).toHaveBeenCalledWith('Список', draft.head.source, [track], 'entry-1')
    expect(importJob.saved).toBeNull()
  })

  it('ошибка сохранения оставляет возможность повтора', async () => {
    io.read.mockResolvedValueOnce(draft)
    await importJob.start('source')
    io.save.mockRejectedValueOnce(new Error('Ошибка записи')).mockResolvedValueOnce({ name: 'Повтор' })
    await expect(importJob.create('Список')).rejects.toThrow('Ошибка записи')
    await expect(importJob.create('Повтор')).resolves.toEqual({ name: 'Повтор' })
    expect(io.save).toHaveBeenCalledTimes(2)
  })
})

describe('точечный повтор на исходном снимке', () => {
  const t = (ref: string) => ({ ref, title: 'A', available: true } as ImportResult['tracks'][number])
  async function prepare() {
    io.read.mockResolvedValueOnce({ ...result('source'), tracks: [t('sp:1'), t('sp:1'), t('sp:2'), t('sp:3')],
      steps: [{ index: 0, track: null, status: 'missing' }, { index: 1, track: null, status: 'missing' },
        { index: 2, track: t('sc:2'), status: 'found' }] })
    await importJob.start('snapshot')
    importJob.choose(0, t('ym:1'), importJob.revision)
  }

  it('Z06 · offline, 429 и неполный ответ не теряют выбор и не запускают запись без запроса', async () => {
    const { offline } = await import('./offline.svelte')
    await prepare()
    try {
      offline.on = true
      await importJob.retryMissing()
      expect(io.retry).not.toHaveBeenCalled()
      expect(importJob.retryError).toContain('офлайна')
      offline.on = false
      io.retry.mockRejectedValueOnce(new Error('HTTP 429'))
      await importJob.retryMissing()
      expect(importJob.retryError).toContain('429')
      expect(io.retry).toHaveBeenCalledOnce()
      io.retry.mockResolvedValueOnce([])
      await importJob.retryMissing()
      expect(importJob.retryError).toContain('часть ответа')
      expect(importJob.summary.missing).toEqual([1])
      io.retry.mockResolvedValueOnce([{index:1,status:'found',track:t('sc:10')}, {index:1,status:'missing',track:null}])
      await importJob.retryMissing()
      expect(io.retry).toHaveBeenCalledTimes(3)
      expect(importJob.retryError).toBeNull()
      expect(importJob.state.steps[1]?.track?.ref).toBe('sc:10')
      expect(importJob.state.manual?.[0]?.ref).toBe('ym:1')
      expect(io.save).not.toHaveBeenCalled()
    } finally { offline.on = false }
  })

  it('пропускает ручные, готовые и ещё не проверенные строки даже при равных ref', async () => {
    await prepare()
    expect(importJob.summary).toMatchObject({ checked: 3, matched: 2, missing: [1] })
    io.retry.mockResolvedValueOnce([0, 1, 2, 3].map(index => ({ index, status:'found', track:t('sc:10') })))
    await importJob.retryMissing()
    expect(io.retry).toHaveBeenCalledWith(expect.any(String), 'entry-1', [[1,t('sp:1')]])
    expect(importJob.state.steps.map(s => s?.track?.ref)).toEqual([undefined, 'sc:10', 'sc:2', undefined])
    expect(importJob.state.manual?.[0]?.ref).toBe('ym:1')
    importJob.choose(0,null,importJob.revision)
    expect(importJob.summary.missing).toEqual([0])
  })

  it('после сетевой ошибки сохраняет ручное решение, при повторе передаёт его на запись в исходном порядке', async () => {
    await prepare()
    io.retry.mockRejectedValueOnce(new Error('offline'))
    await importJob.retryMissing()
    expect(importJob.retryError).toContain('offline')
    expect(importJob.error).toBeNull()
    expect(importJob.summary.missing).toEqual([1])
    io.retry.mockResolvedValueOnce([{index:1,status:'found',track:t('sc:10')}])
    await importJob.retryMissing()
    expect(importJob.retryError).toBeNull()
    const write = deferred<{name:string}>()
    io.save.mockReturnValueOnce(write.promise)
    const saving = importJob.create('saved')
    expect(importJob.saving).toBe(true)
    importJob.choose(0,null,importJob.revision)
    expect(io.save).toHaveBeenCalledWith('saved','scpl:12',[t('ym:1'),t('sc:10'),t('sc:2')],'entry-1')
    expect(importJob.state.manual?.[0]?.ref).toBe('ym:1')
    write.resolve({name:'saved'})
    await saving
    expect(importJob.saving).toBe(false)
  })

  it('после смены аккаунта отбрасывает запоздалый ответ и старый выбор версии', async () => {
    await prepare()
    const revision = importJob.revision
    const late = deferred<ImportResult['steps']>()
    const started = deferred<void>()
    io.retry.mockImplementationOnce(() => { started.resolve(); return late.promise })
    const pending = importJob.retryMissing()
    await started.promise
    await enter('B')
    await prepare()
    late.resolve([{ index:1, status:'found', track:t('ym:99') }])
    await pending
    importJob.choose(1,t('ym:99'),revision)
    expect(importJob.summary.missing).toEqual([1])
  })
})

it('повторное открытие текущего маршрута не обнуляет черновик без перемонтирования', async () => {
  router.go('home')
  openImport('same-page')
  io.read.mockResolvedValueOnce(result('keep'))
  await importJob.start('same-page')
  const revision = importJob.revision
  openImport('same-page')
  expect(importJob.state.head?.title).toBe('keep')
  expect(importJob.revision).toBe(revision)
  expect(io.read).toHaveBeenCalledOnce()
})
