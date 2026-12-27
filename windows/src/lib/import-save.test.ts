import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { onPlaylistEdited, type Playlist, type Track } from './api'
import { invalidateImportScope } from './import-scope'
import { offline } from './offline.svelte'
import { library } from './library.svelte'
import { playlistMenu, withOwn, withPlayableOwn, withFav } from './playlist-menu.svelte'
import { saveQueue, saveToMine } from './save-mine.svelte'
import { player } from '../player/player.svelte'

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
  expect(io.invoke).toHaveBeenCalledWith('import_create', { ...draft, name: 'Источник (копия)', saveOnly: true })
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

it('отказ перечитывания не отменяет подтвержденный id, повтор не пишет второй раз', async () => {
  io.invoke.mockResolvedValueOnce(old).mockRejectedValueOnce('read failed')
  expect(await saveToMine(draft)).toEqual(old)
  expect(library.playlists).toEqual([old])
  expect(io.toast.mock.calls.at(-1)?.[0]).toContain('Не удалось обновить остальные плейлисты.')
  expect(await saveToMine(draft)).toBeNull()
  expect(io.invoke.mock.calls.filter(([cmd]) => cmd === 'import_create')).toHaveLength(1)
})

it('позднее чтение до коммита не откатывает две независимые записи и удаление', async () => {
  let complete!: (p: Playlist[]) => void
  io.invoke.mockImplementationOnce(() => new Promise<Playlist[]>(r => { complete = r }))
  const stale = library.refreshPlaylists()
  const current = () => true
  library.applyPlaylistReceipt(old, current)
  library.applyPlaylistReceipt(fresh, current)
  library.applyPlaylistReceipt({removed: old.id}, current)
  complete([old])
  await stale
  expect(library.playlists).toEqual([fresh])
})

it('два входа к одному источнику не отправляют два IPC; другой источник не блокируется', async () => {
  let release!: () => void
  io.invoke.mockImplementation(async (cmd, args) => {
    if (cmd === 'import_create') {
      if (args.source === draft.source) await new Promise<void>(r => { release = r })
      return args.source === draft.source ? old : fresh
    }
    throw Error('read failed')
  })
  const one = saveToMine(draft), two = saveToMine(draft)
  expect(await saveToMine({...draft,source:'scpl:2'})).toEqual(fresh)
  release()
  expect(await one).toEqual(old)
  expect(await two).toBeNull()
  expect(library.playlists.map(p=>p.id).sort()).toEqual(['fresh','old'])
  expect(io.invoke.mock.calls.filter(([cmd]) => cmd === 'import_create')).toHaveLength(2)
})

it.each(['removeSavedPlaylist','deletePlaylist'] as const)('отложенный %s не отправляет событие в другой профиль', async command => {
  const { api } = await import('./api')
  const p = { ...old, revision: '42', updated_at: 21, owner: null, collaborators: [] }
  let finish!: () => void
  io.invoke.mockImplementationOnce(() => new Promise<void>(r=>{finish=r}))
  const pending = command === 'deletePlaylist' ? api.deletePlaylist(p, 'first') : api.removeSavedPlaylist(p, draft.source, 'first')
  io.stamp='next'
  invalidateImportScope()
  finish()
  await pending
  expect(io.invoke.mock.calls[0][1]).toMatchObject({scopeToken:'first',id:old.id,source:draft.source,revision:'42',updatedAt:21})
  expect(edited).not.toHaveBeenCalled()
})

it('не привязывает кнопку и не сообщает об успехе по ответу другого источника', async () => {
  io.invoke.mockResolvedValueOnce(fresh)
  expect(await saveToMine(draft)).toBeNull()
  expect(library.playlists).toEqual([])
  expect(io.toast.mock.calls.at(-1)?.[0]).toBe('Плейлист изменился. Открой его заново.')
  expect(edited).not.toHaveBeenCalled()
})

it('создание из Медиатеки со старым или неподтвержденным профилем не меняет модель; при отказе чтения оставляет свою квитанцию', async () => {
  io.stamp=''
  expect(await library.createPlaylist('Пустой')).toBeNull()
  expect(io.invoke).not.toHaveBeenCalled()
  io.stamp='first'
  io.invoke.mockResolvedValueOnce(old).mockRejectedValueOnce('read failed')
  expect(await library.createPlaylist('Пустой')).toEqual(old)
  expect(io.invoke).toHaveBeenCalledWith('create_playlist', {name:'Пустой',tracks:[],scopeToken:'first'})
  expect(library.playlists).toEqual([old])
  expect(io.toast.mock.calls.at(-1)?.[0]).toContain('Не удалось обновить остальные плейлисты.')
})

it('сохраняет выбранные вхождения в порядке очереди, даже соседние с одинаковым ref', async () => {
  const prior = { tracks: player.tracks, order: player.order, entryIds: player.entryIds }
  try {
    Object.assign(player, {
      tracks: [{ref:'sc:1', title:'a'}, {ref:'ym:2'}, {ref:'sc:1',title:'b'}],
      order: [2,0,1], entryIds: [17,18,19],
    })
    io.invoke.mockResolvedValueOnce(fresh).mockResolvedValueOnce([fresh])
    expect(await saveQueue(new Set([17,19]))).toEqual(fresh)
    expect(io.invoke.mock.calls[0][1].tracks.map((t:Track) => t.title)).toEqual(['b','a'])
    expect(player.order).toEqual([2,0,1])
    io.invoke.mockClear()
    expect(await saveQueue(new Set([19,999]))).toBeNull()
    expect(io.invoke).not.toHaveBeenCalled()
  } finally { Object.assign(player, prior) }
})
