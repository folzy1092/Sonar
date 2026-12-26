// Список каналов сборок из /me хранится на устройстве (`update.known_channels`, docs/UPDATE_CHANNELS.md): каждый
// успешный ответ его обновляет, недоступный сервер не трогает, выход из аккаунта стирает.
import { beforeEach, describe, expect, it, vi } from 'vitest'

const invoke = vi.hoisted(() => vi.fn())
vi.mock('@tauri-apps/api/core', () => ({ invoke }))
vi.mock('@tauri-apps/api/event', () => ({ listen: async () => () => {} }))
vi.mock('./tauri', () => ({ isTauri: true }))
vi.mock('./share', () => ({ clearShareCodes: () => {} }))
vi.mock('./offline.svelte', () => ({ offline: { on: false } }))
const store = vi.hoisted(() => new Map<string, unknown>())
vi.mock('./settings.svelte', () => ({
  settings: { changeLibrary: async () => {}, get: (key: string) => store.get(key) ?? (key === 'update.known_channels' ? [] : undefined), set: (key: string, value: unknown) => store.set(key, value) },
}))

const { account } = await import('./account.svelte')

const user = (build_channels?: string[]) => ({ id: 'me', login: 'me', username: 'me', display_name: 'Me', build_channels })

beforeEach(() => {
  invoke.mockReset()
  store.clear()
})

describe('каналы сборок на устройстве', () => {
  it('успешный /me сохраняет список, недоступный сервер его не стирает', async () => {
    invoke.mockImplementation(async (command: string) => (command === 'account_me' ? user(['release', 'dev', 'beta']) : undefined))
    await account.refresh()
    expect(store.get('update.known_channels')).toEqual(['dev', 'beta', 'release'])
    invoke.mockImplementation(async () => {
      throw new Error('error sending request')
    })
    await account.refresh()
    await expect(account.reread()).rejects.toThrow('error sending request')
    expect(store.get('update.known_channels')).toEqual(['dev', 'beta', 'release'])
  })

  it('ответ без поля не трогает сохранённое, новый ответ заменяет его', async () => {
    store.set('update.known_channels', ['dev', 'beta', 'release'])
    invoke.mockResolvedValueOnce(user())
    await account.reread()
    expect(store.get('update.known_channels')).toEqual(['dev', 'beta', 'release'])
    invoke.mockResolvedValueOnce(user(['release']))
    expect((await account.reread())?.build_channels).toEqual(['release'])
    expect(store.get('update.known_channels')).toEqual(['release'])
  })

  it('выход и отозванная сессия стирают список', async () => {
    store.set('update.known_channels', ['dev', 'beta', 'release'])
    invoke.mockResolvedValue(undefined)
    await account.logout()
    expect(store.get('update.known_channels')).toEqual([])
    store.set('update.known_channels', ['dev', 'release'])
    invoke.mockRejectedValueOnce('signed_out')
    expect(await account.reread()).toBeNull()
    expect(store.get('update.known_channels')).toEqual([])
  })
})
