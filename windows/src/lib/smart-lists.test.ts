import { beforeEach, expect, it, vi } from 'vitest'

const f = vi.hoisted(() => ({
  smartPlaylist: vi.fn(),
  createPlaylist: vi.fn(),
  shown: [] as string[],
}))
vi.mock('./api', () => ({
  api: { smartPlaylist: f.smartPlaylist },
  errorText: (e: unknown) => `ошибка: ${(e as Error).message}`,
}))
vi.mock('./library.svelte', () => ({ library: { createPlaylist: f.createPlaylist, version: 0 } }))
vi.mock('./toast.svelte', () => ({ toast: { show: (text: string) => f.shown.push(text) } }))

import { smartLists } from './smart-lists.svelte'
import type { SmartPlaylist } from './api'

const smart = (tracks: unknown) => ({ id: 's1', name: 'Мой умный', tracks }) as unknown as SmartPlaylist

beforeEach(() => {
  f.shown.length = 0
  vi.clearAllMocks()
})

it('shows the error text, not "no tracks", when reading the smart playlist fails', async () => {
  f.smartPlaylist.mockRejectedValue(new Error('нет связи'))
  const copy = await smartLists.snapshot(smart(null))
  expect(copy).toBeNull()
  expect(f.shown).toEqual(['ошибка: нет связи'])
  expect(f.createPlaylist).not.toHaveBeenCalled()
})

it('says there is nothing to save when the playlist is really empty', async () => {
  f.smartPlaylist.mockResolvedValue(smart([]))
  const copy = await smartLists.snapshot(smart(null))
  expect(copy).toBeNull()
  expect(f.shown).toEqual(['В плейлисте нет треков — сохранять нечего'])
})

it('saves the loaded tracks as a regular playlist', async () => {
  const tracks = [{ ref: 'sc:1' }]
  f.smartPlaylist.mockResolvedValue(smart(tracks))
  f.createPlaylist.mockResolvedValue({ name: 'Мой умный', track_count: 1 })
  const copy = await smartLists.snapshot(smart(null))
  expect(f.createPlaylist).toHaveBeenCalledWith('Мой умный', tracks)
  expect(copy).not.toBeNull()
})

it('не записывает прочитанные строки после смены профиля во время чтения', async () => {
  const { invalidateImportScope } = await import('./import-scope')
  let finish!: (value: SmartPlaylist) => void
  f.smartPlaylist.mockReturnValueOnce(new Promise<SmartPlaylist>(resolve => { finish = resolve }))
  const work = smartLists.snapshot(smart(null))
  invalidateImportScope()
  finish(smart([{ref:'sc:fixture'}]))
  expect(await work).toBeNull()
  expect(f.createPlaylist).not.toHaveBeenCalled()
  expect(f.shown).toEqual([])
})
