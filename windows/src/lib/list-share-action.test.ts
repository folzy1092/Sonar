import { beforeEach, describe, expect, it, vi } from 'vitest'
import type { ListShareBody } from './list-share'

const account = vi.hoisted(() => ({ signedIn: true, shareCode: vi.fn() }))
const toast = vi.hoisted(() => ({ show: vi.fn() }))
const offline = vi.hoisted(() => ({ on: false }))
const sharedLive = vi.hoisted(() => ({ remember: vi.fn() }))
vi.mock('./account.svelte', () => ({ account }))
vi.mock('./offline.svelte', () => ({ offline }))
vi.mock('./toast.svelte', () => ({ toast }))
vi.mock('./list-share-live.svelte', () => ({ sharedLive }))

const { shareList } = await import('./list-share-action')

const body = { kind: 'playlist', source: 'pl:pl_1', name: 'x', title: 'x', artist: null, cover: null, tracks: [] } as unknown as ListShareBody

beforeEach(() => {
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
    expect(account.shareCode).toHaveBeenCalledTimes(1)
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
