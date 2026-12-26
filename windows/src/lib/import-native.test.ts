import { afterEach, describe, expect, it, vi } from 'vitest'
import { api, onPlaylistEdited } from './api'
import { settings } from './settings.svelte'
import { invalidateImportScope } from './import-scope'

const invoke = vi.hoisted(() => vi.fn())
vi.mock('@tauri-apps/api/core', () => ({ invoke }))
vi.mock('./tauri', () => ({ isTauri: true }))
vi.mock('./i18n.svelte', () => ({ t: (text: string) => text }))

const select = (scopeToken?: string) => settings.replaceProfileOverrides({ scopeToken, values: [] })
afterEach(() => { select(); invoke.mockReset() })

describe('поколение сессии при передаче плейлиста в Rust', () => {
  it('оба способа сохранения получают подтверждённое поколение, в том числе у гостя', async () => {
    invoke.mockResolvedValue({ id: 'p' })
    select('guest-1')
    await api.importCreate('A', 'scpl:1', [])
    expect(invoke).toHaveBeenCalledWith('import_create', { name: 'A', source: 'scpl:1', tracks: [], scopeToken: 'guest-1' })
    select('account-2')
    await api.importPlaylist('scpl:2', 'B')
    expect(invoke).toHaveBeenCalledWith('import_playlist', { plRef: 'scpl:2', name: 'B', scopeToken: 'account-2' })
  })

  it('до подтверждения аккаунта запись не отправляется', async () => {
    select()
    await expect(api.importCreate('A', 'scpl:1', [])).rejects.toThrow('Не удалось подтвердить аккаунт')
    await expect(api.importPlaylist('scpl:2')).rejects.toThrow('Не удалось подтвердить аккаунт')
    expect(invoke).not.toHaveBeenCalled()
  })

  it('поздний ответ после A → B → A не обновляет живую ссылку', async () => {
    const edited = vi.fn()
    const off = onPlaylistEdited(edited)
    try {
      select('a-1')
      invoke.mockResolvedValue({ id: 'new' })
      const pending = api.importCreate('A', 'scpl:1', [])
      invalidateImportScope(); select('b-2')
      invalidateImportScope(); select('a-3')
      await pending
      expect(edited).not.toHaveBeenCalled()
      await api.importCreate('A', 'scpl:1', [])
      expect(edited).toHaveBeenCalledTimes(1)
    } finally { off() }
  })

  it.each(['profile_stale', 'profile_unavailable'])('показывает понятную ошибку вместо %s', async code => {
    select('a-1')
    invoke.mockRejectedValue(code)
    await expect(api.importCreate('A', 'scpl:1', [])).rejects.toThrow('аккаунт')
  })
})
