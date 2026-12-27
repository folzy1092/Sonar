import { beforeEach, describe, expect, it, vi } from 'vitest'
import { confirm } from './confirm.svelte'
import { acceptLibraryStamp, invalidateImportScope } from './import-scope'
import type { ListShareBody } from './list-share'

const account = vi.hoisted(() => ({ signedIn: true, shareCode: vi.fn(), lookupListLink: vi.fn(), revokeListLink: vi.fn() }))
const toast = vi.hoisted(() => ({ show: vi.fn() }))
const offline = vi.hoisted(() => ({ on: false }))
const sharedLive = vi.hoisted(() => ({ remember: vi.fn(), forget: vi.fn() }))
vi.mock('./account.svelte', () => ({ account }))
vi.mock('./offline.svelte', () => ({ offline }))
vi.mock('./toast.svelte', () => ({ toast }))
vi.mock('./list-share-live.svelte', () => ({ sharedLive }))

const { shareList } = await import('./list-share-action')

const body = { kind: 'playlist', source: 'pl:pl_1', name: 'x', title: 'x', artist: null, cover: null, tracks: [] } as unknown as ListShareBody

beforeEach(() => {
  acceptLibraryStamp('v1')
  account.lookupListLink.mockReset().mockResolvedValue(null)
  account.revokeListLink.mockReset().mockResolvedValue(true)
  vi.restoreAllMocks()
  vi.spyOn(confirm, 'ask').mockResolvedValue(true)
  account.shareCode.mockReset()
  toast.show.mockClear()
  sharedLive.remember.mockClear()
  offline.on = false
  Object.defineProperty(globalThis, 'navigator', { value: { clipboard: { writeText: vi.fn(async () => {}) } }, configurable: true })
})

describe('shareList: повторное нажатие', () => {
  it('второй вызов во время запроса не шлёт второй запрос и не даёт второй тост', async () => {
    let answer!: (code: string) => void
    account.shareCode.mockImplementationOnce(() => new Promise<string>((resolve) => { answer = resolve }))
    const first = shareList(body)
    await shareList(body)
    await vi.waitFor(() => expect(account.shareCode).toHaveBeenCalledTimes(1))
    expect(toast.show).toHaveBeenCalledTimes(1)
    answer('abc')
    await first
    expect(toast.show).toHaveBeenCalledTimes(2)
    expect(toast.show).toHaveBeenLastCalledWith('Ссылка на плейлист скопирована')
  })

  it('тост «Готовим ссылку…» живёт дольше таймаута запроса (15 с)', async () => {
    account.shareCode.mockResolvedValueOnce('abc')
    await shareList(body)
    expect(toast.show.mock.calls[0][1]).toBeGreaterThan(15_000)
  })

  it('после ошибки флаг сброшен — следующее нажатие снова шлёт запрос', async () => {
    account.shareCode.mockRejectedValueOnce(new Error('boom')).mockResolvedValueOnce('abc')
    await shareList(body)
    await shareList(body)
    expect(account.shareCode).toHaveBeenCalledTimes(2)
  })
})

describe('R08 · публичная карточка', () => {
  it('до подтверждения не отправляет даже одну запись, отмена не меняет буфер', async () => {
    vi.mocked(confirm.ask).mockResolvedValueOnce(false)
    await shareList({ ...body, tracks:[{ ref:'sc:1', title:'Первая', artist:'Автор' }] })
    expect(confirm.ask).toHaveBeenCalledWith(expect.objectContaining({
      preview: expect.objectContaining({ lines: ['Первая — Автор'] }),
    }))
    expect(account.shareCode).not.toHaveBeenCalled()
    expect(navigator.clipboard.writeText).not.toHaveBeenCalled()
  })

  it('при выходе закрывает карточку и игнорирует старое намерение', async () => {
    vi.restoreAllMocks()
    const pending = shareList(body)
    await vi.waitFor(() => expect(confirm.current?.preview?.title).toBe('x'))
    invalidateImportScope()
    expect(confirm.current).toBeNull()
    await pending
    expect(account.shareCode).not.toHaveBeenCalled()
  })

  it('после отзыва не отправляет старый состав и прекращает обновления', async () => {
    account.lookupListLink.mockResolvedValueOnce('abc1234')
    vi.mocked(confirm.ask).mockImplementationOnce(async q => { q.preview?.revoke?.choose(); return false })
    await shareList(body)
    expect(confirm.ask).toHaveBeenCalledTimes(2)
    expect(account.revokeListLink).toHaveBeenCalledWith('abc1234','v1')
    expect(sharedLive.forget).toHaveBeenCalledWith('pl_1')
    expect(account.shareCode).not.toHaveBeenCalled()
  })

  it('позволяет отозвать старую ссылку после удаления последнего трека', async () => {
    account.lookupListLink.mockResolvedValueOnce('abc1234')
    await shareList(null, 'pl:pl_1')
    expect(confirm.ask).toHaveBeenCalledWith(expect.objectContaining({ danger:true }))
    expect(account.revokeListLink).toHaveBeenCalledWith('abc1234','v1')
    expect(account.shareCode).not.toHaveBeenCalled()
  })
})
