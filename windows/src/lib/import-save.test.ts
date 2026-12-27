import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { onPlaylistEdited, type Playlist, type Track } from './api'
import { invalidateImportScope } from './import-scope'
import { offline } from './offline.svelte'
import { library } from './library.svelte'
import { playlistMenu, withOwn, withPlayableOwn, withFav } from './playlist-menu.svelte'
import { saveQueue, saveToMine } from './save-mine.svelte'

const io = vi.hoisted(() => ({ stamp: 'first', quota: false, invoke: vi.fn(), toast: vi.fn() }))
vi.mock('@tauri-apps/api/core', () => ({ invoke: io.invoke }))
vi.mock('./settings.svelte', () => ({ settings: { verifiedProfileStamp: () => io.stamp } }))
vi.mock('./tauri', () => ({ isTauri: true }))
vi.mock('./toast.svelte', () => ({ toast: { show: io.toast } }))
vi.mock('./downloads.svelte', () => ({ downloads: {} }))
vi.mock('./my-subscription.svelte', () => ({ myQuotasOn: () => io.quota, mySubscription: () => ({ unlimited: true }) }))
vi.mock('./i18n.svelte', () => ({ t: (s: string) => s, lang: () => 'ru' }))
vi.mock('../app/router.svelte', () => ({ router: { go: vi.fn() } }))
vi.mock('../player/player.svelte', () => ({ player: { tracks: [{ ref: 'sc:1' }, { ref: 'ym:1' }], order: [0, 1, 0], context: null, contextTitle: null } }))

const draft = { scopeToken: 'first', name: 'Источник', source: 'scpl:1', tracks: [{ ref: 'sc:1' } as Track] }
const old = { id: 'old', name: 'Ранее сохранённый', source_ref: draft.source } as Playlist
const fresh = { id: 'fresh', name: 'Своё название', source_ref: 'scpl:2' } as Playlist
const edited = vi.fn()
let off: () => void
beforeEach(() => {
  io.quota = false
  offline.on = false
  offline.refs = new Set()
  io.stamp = 'first'
  library.playlists = []
  off = onPlaylistEdited(edited)
})
afterEach(() => {
  off()
  vi.resetAllMocks()
})

it('запоздалое сохранение после повторного входа не вызывает обновление и уведомление о правке', async () => {
  io.invoke.mockResolvedValueOnce(old).mockResolvedValueOnce([old])
  const pending = saveToMine(draft)
  invalidateImportScope()
  invalidateImportScope()
  library.playlists = [fresh]
  const result = await pending
  expect(edited).not.toHaveBeenCalled()
  expect(io.invoke).toHaveBeenCalledTimes(1)
  expect(library.playlists).toEqual([fresh])
  expect(io.toast).not.toHaveBeenCalled()
  expect(result).toBeNull()
})

it('ответ со старым списком после смены аккаунта не заменяет новую медиатеку', async () => {
  io.invoke.mockResolvedValueOnce(old).mockImplementationOnce(async () => {
    invalidateImportScope()
    library.playlists = [fresh]
    return [old]
  })
  const result = await saveToMine(draft)
  expect(edited).toHaveBeenCalledWith(old.id, false)
  expect(library.playlists).toEqual([fresh])
  expect(io.toast).not.toHaveBeenCalled()
  expect(result).toBeNull()
})

it('в текущем аккаунте сохраняет и сообщает об изменении один раз', async () => {
  io.invoke.mockResolvedValueOnce(old).mockResolvedValueOnce([old])
  expect(await saveToMine(draft)).toEqual(old)
  expect(io.invoke).toHaveBeenCalledWith('import_create', { ...draft, name: 'Источник (копия)' })
  expect(edited).toHaveBeenCalledTimes(1)
  expect(library.playlists).toEqual([old])
  expect(io.toast).toHaveBeenCalledOnce()
})

it('«Ещё копия» из прошлого аккаунта не копирует треки в новый', async () => {
  library.playlists = [old]
  await saveToMine(draft)
  const copy = io.toast.mock.calls[0][3]
  expect(copy.label).toBe('Ещё копия')
  invalidateImportScope()
  library.playlists = [fresh]
  await copy.run()
  expect(io.invoke).not.toHaveBeenCalled()
  expect(library.playlists).toEqual([fresh])
})

it('запоздалый список и повторная копия не получают новое поколение поверх старого', async () => {
  library.playlists = [old]
  await saveToMine(draft)
  const copy = io.toast.mock.calls[0][3]
  io.stamp = 'next'
  library.playlists = []
  await copy.run()
  await saveToMine(draft)
  expect(io.invoke).not.toHaveBeenCalled()
})

it('ошибка старого переноса не показывается после выхода', async () => {
  io.invoke.mockRejectedValueOnce(new Error('Ошибка сохранения'))
  const pending = saveToMine(draft)
  invalidateImportScope()
  expect(await pending).toBeNull()
  expect(io.toast).not.toHaveBeenCalled()
})

it('явная копия в текущем аккаунте не меняет сохранённый источник', async () => {
  library.playlists = [old]
  const duplicate = { ...old, id: 'copy', source_ref: null }
  io.invoke.mockResolvedValueOnce(duplicate).mockResolvedValueOnce([old, duplicate])
  await saveToMine(draft)
  const copy = io.toast.mock.calls[0][3]
  expect(await copy.run()).toEqual(duplicate)
  expect(io.invoke).toHaveBeenCalledWith('create_playlist', expect.objectContaining({ scopeToken: 'first' }))
  expect(io.invoke.mock.calls.map(([cmd]) => cmd)).toEqual(['create_playlist', 'playlists'])
  expect(library.playlists).toEqual([old, duplicate])
  expect(edited).not.toHaveBeenCalled()
})

it('«Сделать копию» не передаёт треки старого аккаунта в новый', async () => {
  playlistMenu.openOwn(old, 0, 0)
  io.invoke.mockResolvedValueOnce({ ...old, tracks: draft.tracks })
  const pending = withOwn((tracks, pl) => saveToMine({ name: pl.name, tracks }))
  invalidateImportScope()
  library.playlists = [fresh]
  await pending
  expect(io.invoke.mock.calls.map(([cmd]) => cmd)).toEqual(['playlist'])
  expect(library.playlists).toEqual([fresh])
  expect(io.toast).not.toHaveBeenCalled()
})

it('«В очередь» не добавляет Любимые после повторного входа', async () => {
  playlistMenu.openFav(0, 0)
  io.invoke.mockResolvedValueOnce(draft.tracks)
  const queue = vi.fn()
  const pending = withFav(queue, 'Добавлено')
  invalidateImportScope()
  invalidateImportScope()
  await pending
  expect(io.invoke).toHaveBeenCalledWith('favorites', undefined)
  expect(queue).not.toHaveBeenCalled()
  expect(io.toast).not.toHaveBeenCalled()
})

it.each(['own', 'fav'])('меню %s не показывает ошибку предыдущей сессии', async kind => {
  if (kind === 'own') playlistMenu.openOwn(old, 0, 0)
  else playlistMenu.openFav(0, 0)
  io.invoke.mockRejectedValueOnce(new Error('Сбой чтения'))
  const pending = kind === 'own' ? withOwn(vi.fn()) : withFav(vi.fn())
  invalidateImportScope()
  await pending
  expect(io.toast).not.toHaveBeenCalled()
})

it.each(['own', 'fav'])('меню %s проверяет сессию после действия', async kind => {
  if (kind === 'own') playlistMenu.openOwn(old, 0, 0)
  else playlistMenu.openFav(0, 0)
  io.invoke.mockResolvedValueOnce(kind === 'own' ? { ...old, tracks: draft.tracks } : draft.tracks)
  const action = vi.fn(async () => {
    await Promise.resolve()
    invalidateImportScope()
    return 'Готово'
  })
  await (kind === 'own' ? withOwn(action) : withFav(action, 'Добавлено'))
  expect(action).toHaveBeenCalledOnce()
  expect(io.toast).not.toHaveBeenCalled()
})

it.each(['очередь', 'копия'])('привязывает локальное сохранение к сессии и игнорирует поздний ответ (%s)', async kind => {
  io.invoke.mockResolvedValueOnce(fresh).mockResolvedValueOnce([fresh])
  const pending = kind === 'очередь' ? saveQueue() : saveToMine({ name: 'Сет', tracks: draft.tracks })
  io.stamp = 'next'
  invalidateImportScope()
  expect(await pending).toBeNull()
  expect(io.invoke).toHaveBeenCalledOnce()
  expect(io.invoke).toHaveBeenCalledWith('create_playlist', expect.objectContaining({ scopeToken: 'first' }))
  expect(io.toast).not.toHaveBeenCalled()
  expect(library.playlists).toEqual([])
})

it('без подтверждённого профиля нет записи очереди и копии', async () => {
  io.stamp = ''
  expect(await saveQueue()).toBeNull()
  expect(await saveToMine({ name: 'Сет', tracks: draft.tracks })).toBeNull()
  expect(io.invoke).not.toHaveBeenCalled()
})

it('«Найти дубли» получает id открытого плейлиста до сброса меню', () => {
  const go = vi.fn()
  for (const pl of [old, fresh]) {
    playlistMenu.openOwn(pl, 0, 0)
    playlistMenu.runAndClose(() => go('dupes', playlistMenu.own!.id))
    expect(go).toHaveBeenLastCalledWith('dupes', pl.id)
    expect(playlistMenu.own).toBeNull()
  }
})


it('T11 и T15. Открытое меню применяет новый режим Free до фильтра по скачанным файлам', async () => {
  const tracks = Array.from({ length: 2000 }, (_, i) => ({ ref: 'sc:' + (i + 1), item_id: 'k' + (i + 1) }))
  const pl = { ...old, id: 'pl_q', collaborators: [], owner: null }
  playlistMenu.openOwn(pl, 0, 0)
  io.invoke.mockResolvedValueOnce({ ...pl, tracks })
  const play = vi.fn()
  const pending = withPlayableOwn(play)
  io.quota = true
  const downloaded = [...tracks.slice(470, 500), ...tracks.slice(500, 512)].map(x => x.ref)
  offline.refs = new Set(downloaded)
  offline.on = true
  await pending
  expect(play.mock.calls[0][0]).toEqual(tracks.slice(470, 500))
  expect([...offline.refs]).toEqual(downloaded)
  expect(io.invoke.mock.calls).toEqual([['playlist', { id: pl.id }]])
})

it('T15. Меню не передаёт прежний список после смены профиля до нажатия', async () => {
  playlistMenu.openOwn(old, 0, 0)
  invalidateImportScope()
  const action = vi.fn()
  await withPlayableOwn(action)
  expect(action).not.toHaveBeenCalled()
  expect(io.invoke).not.toHaveBeenCalled()
})
