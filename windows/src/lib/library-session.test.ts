// Настоящие классы аккаунта, медиатеки и пульта. Все ответы локальные, моменты завершения задаёт тест.
import { beforeEach, describe, expect, it, vi } from 'vitest'
import type { Playlist, Track } from './api'

const io = vi.hoisted(() => ({
  quota: false, invoke: vi.fn(), command: vi.fn(), sync: vi.fn(), ended: vi.fn(), change: vi.fn(), reload: vi.fn(), set: vi.fn(),
  show: vi.fn(), fillLiked: vi.fn(), playList: vi.fn(), addToQueue: vi.fn(), control: vi.fn(),
  api: {
    playlist: vi.fn(), likedRefs: vi.fn(), playlists: vi.fn(), getSetting: vi.fn(), setLike: vi.fn(), syncAllowMassDelete: vi.fn(),
    addToPlaylist: vi.fn(), createPlaylist: vi.fn(), clearFavorites: vi.fn(), removeDuplicates: vi.fn(),
    restoreDuplicates: vi.fn(), cachedTracks: vi.fn(), remoteStatus: vi.fn(), remoteSetPairLimit: vi.fn(async () => {}),
    remoteSetEnabled: vi.fn(async () => {}), remoteState: vi.fn(async () => {}),
  },
}))
vi.mock('@tauri-apps/api/core', () => ({ invoke: io.invoke }))
vi.mock('@tauri-apps/api/event', () => ({ listen: async (_: string, listener: () => void) => io.ended.mockImplementation(listener) }))
vi.mock('./tauri', () => ({ isTauri: true }))
vi.mock('./api', () => ({
  api: io.api, errorText: String,
  onRemoteCommand: (listener: () => void) => io.command.mockImplementation(listener),
  onSyncApplied: (listener: () => void) => io.sync.mockImplementation(listener),
  onRemotePaired: vi.fn(), onRemoteChanged: vi.fn(),
}))
vi.mock('./settings.svelte', () => ({ settings: { loaded: true, verifiedProfileStamp: () => 'fixture', get: (key: string) => key === 'remote.enabled' ? false : [], set: io.set, changeLibrary: io.change, reload: io.reload } }))
vi.mock('./i18n.svelte', () => ({ t: (text: string) => text }))
vi.mock('./format', () => ({ tracksText: String }))
vi.mock('./offline.svelte', () => ({ offline: { on: false } }))
vi.mock('./my-subscription.svelte', () => ({ mySubscription: () => ({ unlimited: true }), myQuotasOn: () => io.quota, testFreeOn: () => false }))
vi.mock('./free-test.svelte', () => ({ freeTest: { sync: vi.fn() } }))
vi.mock('./share', () => ({ clearShareCodes: vi.fn() }))
vi.mock('./downloads.svelte', () => ({ downloads: { fillLiked: io.fillLiked } }))
vi.mock('./toast.svelte', () => ({ toast: { show: io.show } }))
vi.mock('../player/my-wave.svelte', () => ({ wave: { start: vi.fn() } }))
vi.mock('../player/player.svelte', () => ({
  player: { current: null, upNext: [], playList: io.playList, addToQueue: io.addToQueue, command: io.control },
}))

const { account } = await import('./account.svelte')
const { library } = await import('./library.svelte')
const { remote } = await import('./remote.svelte')
const { invalidateImportScope } = await import('./import-scope')
remote.init()

function pending<T>() {
  let finish!: (value: T) => void
  let fail!: (error: unknown) => void
  const promise = new Promise<T>((resolve, reject) => { finish = resolve; fail = reject })
  return { promise, finish, fail }
}
const flush = async () => { for (let i = 0; i < 8; i++) await Promise.resolve() }
const user = (id: string) => ({ id, username: id, display_name: id })
const track = (ref: string) => ({ ref } as Track)
const playlist = (id: string) => ({ id, name: id } as Playlist)
const enter = async (id: string) => { await account.login(id, 'fixture'); await flush() }

let owner = 'A'
beforeEach(async () => {
  io.quota = false
  owner = 'A'
  for (const mock of Object.values(io.api)) mock.mockReset()
  io.invoke.mockReset().mockImplementation(async (cmd: string, args?: { login: string }) => {
    if (cmd === 'account_login') owner = args!.login
    if (cmd === 'account_status') return { server: 'local', signed_in: true, user: user(owner) }
    if (cmd === 'account_ping') return false
    return user(owner)
  })
  io.api.likedRefs.mockImplementation(async () => [owner])
  io.api.playlists.mockImplementation(async () => [playlist(owner)])
  io.api.setLike.mockResolvedValue(undefined)
  await enter(owner)
  await library.load(true)
  vi.clearAllMocks()
})

describe('смена входа при работе с медиатекой', () => {
  it('перечитывает библиотеку при смене даже без sync-applied, позднее чтение не возвращает A', async () => {
    const slow = pending<string[]>()
    io.api.likedRefs.mockReturnValueOnce(slow.promise)
    const loading = library.load(true)
    await enter('B')
    expect(library.ready).toBe(true)
    expect(library.playlists.map(p => p.id)).toEqual(['B'])
    slow.finish(['A'])
    await loading
    expect([...library.liked]).toEqual(['B'])
    expect(library.playlists.map(p => p.id)).toEqual(['B'])
  })

  it('до ответа B список пуст, а обычный /me и обновление области того же владельца не удаляют данные', async () => {
    await account.refresh()
    expect(io.api.likedRefs).not.toHaveBeenCalled()
    const slow = pending<string[]>()
    io.api.likedRefs.mockReturnValueOnce(slow.promise)
    invalidateImportScope()
    expect([...library.liked]).toEqual(['A'])
    await flush()
    slow.finish(['A'])
    await flush()
    const b = pending<string[]>()
    io.api.likedRefs.mockReturnValueOnce(b.promise)
    await enter('B')
    expect(library.ready).toBe(false)
    expect(library.liked.size).toBe(0)
    expect(library.playlists).toEqual([])
    b.finish(['B'])
    await flush()
    expect([...library.liked]).toEqual(['B'])
  })

  it('при старте уведомление об области не оставляет зависшее чтение единственным', async () => {
    const slow = pending<string[]>()
    io.api.likedRefs.mockReturnValueOnce(slow.promise)
    const loading = library.load(true)
    invalidateImportScope()
    invalidateImportScope()
    await flush()
    slow.finish(['stale'])
    await loading
    expect(library.ready).toBe(true)
    expect([...library.liked]).toEqual(['A'])
  })

  it('старый refreshPlaylists и сохранение плейлиста не завершают операцию после A → B → A', async () => {
    const read = pending<Playlist[]>(), write = pending<Playlist>()
    io.api.playlists.mockReturnValueOnce(read.promise)
    io.api.createPlaylist.mockReturnValueOnce(write.promise)
    const oldRead = library.refreshPlaylists(), oldWrite = library.createPlaylist('old')
    await enter('B')
    await enter('A')
    read.finish([playlist('old')])
    write.finish(playlist('old'))
    await oldRead
    await expect(oldWrite).resolves.toBeNull()
    expect(library.playlists.map(p => p.id)).toEqual(['A'])
    expect(io.show).not.toHaveBeenCalled()
  })

  it('не запускает следующие лайки и автоскачивание после смены', async () => {
    const gate = pending<void>()
    io.api.setLike.mockReturnValueOnce(gate.promise)
    const job = library.likeAll([track('x'), track('y'), track('z')])
    await enter('B')
    gate.finish()
    await expect(job).resolves.toBe(0)
    expect(io.api.setLike.mock.calls.map(c => c[0])).toEqual(['z'])
    expect(io.fillLiked).not.toHaveBeenCalled()
    expect([...library.liked]).toEqual(['B'])
  })

  it('отменяет удаление и добавление после ожидания настройки или разрешения', async () => {
    const remove = pending<void>(), position = pending<string>()
    io.api.syncAllowMassDelete.mockReturnValueOnce(remove.promise)
    io.api.getSetting.mockReturnValueOnce(position.promise)
    const removing = library.unlikeAll([track('A')])
    const adding = library.addToPlaylist(playlist('A'), [track('x')])
    await enter('B')
    remove.finish()
    position.finish('start')
    await adding
    await expect(removing).resolves.toBe(0)
    expect(io.api.setLike).not.toHaveBeenCalled()
    expect(io.api.addToPlaylist).not.toHaveBeenCalled()
  })

  it('старое действие «Отменить» не восстанавливает строки после повторного входа', async () => {
    io.api.removeDuplicates.mockResolvedValueOnce({ items: [{}] })
    await library.removeDuplicates('favorites', ['id'])
    const undo = io.show.mock.calls.at(-1)![2]
    await account.logout()
    await enter('A')
    await undo.run()
    expect(io.api.restoreDuplicates).not.toHaveBeenCalled()
  })

  it('поздняя ошибка лайка не вызывает тост и не перечитывает B', async () => {
    const edit = pending<void>()
    io.api.setLike.mockReturnValueOnce(edit.promise)
    const toggling = library.toggleLike(track('x'))
    await enter('B')
    const reads = io.api.likedRefs.mock.calls.length
    edit.fail(new Error('old'))
    await toggling
    expect(io.show).not.toHaveBeenCalled()
    expect(io.api.likedRefs).toHaveBeenCalledTimes(reads)
  })
})

describe('отложенные команды пульта', () => {
  it.each(['like', 'play', 'queue_add'])('сбрасывает %s при смене входа в resolve', async type => {
    const read = pending<Track[]>()
    io.api.cachedTracks.mockReturnValueOnce(read.promise)
    io.command({ type, ref: 'sc:1' })
    await flush()
    expect(io.api.cachedTracks).toHaveBeenCalledOnce()
    io.command({ type: 'next' })
    await enter('B')
    io.command({ type: 'prev' })
    await flush()
    read.finish([track('sc:1')])
    await flush()
    expect(io.control.mock.calls).toEqual([['prev']])
    expect(io.api.setLike).not.toHaveBeenCalled()
    expect(io.playList).not.toHaveBeenCalled()
    expect(io.addToQueue).not.toHaveBeenCalled()
  })

  it('не доверяет старому статусу и не продолжает reloadSynced после выхода', async () => {
    const status = pending<unknown>(), likes = pending<string[]>()
    io.api.remoteStatus.mockReturnValueOnce(status.promise)
    const old = remote.refresh()
    io.api.likedRefs.mockReturnValueOnce(likes.promise)
    io.sync()
    await enter('B')
    likes.finish(['A'])
    status.finish({ old: true })
    await old
    await flush()
    expect(remote.status).not.toEqual({ old: true })
    expect(io.reload).not.toHaveBeenCalled()
    expect(io.change).toHaveBeenCalledOnce()
  })

  it('после повторного входа пульт выполняет новые команды последовательно', async () => {
    const read = pending<Track[]>()
    io.api.cachedTracks.mockReturnValueOnce(read.promise)
    io.command({ type: 'play', ref: 'sc:1' })
    io.command({ type: 'next' })
    await flush()
    expect(io.control).not.toHaveBeenCalled()
    read.finish([track('sc:1')])
    await flush()
    expect(io.playList).toHaveBeenCalledWith([track('sc:1')], 0, 'remote')
    expect(io.control).toHaveBeenCalledWith('next')
  })
})

describe('границы сессии аккаунта', () => {
  it('повторный /me не перезагружает настройки, смена владельца и выход читают их локально', async () => {
    await account.refresh()
    await enter('A')
    expect(io.change).not.toHaveBeenCalled()
    io.set.mockClear()
    await enter('B')
    expect(io.change).toHaveBeenCalledOnce()
    expect(io.set).toHaveBeenCalledWith('profile.name', 'B')
    expect(io.set).toHaveBeenCalledWith('profile.username', 'B')
    expect(io.change.mock.invocationCallOrder[0]).toBeLessThan(io.set.mock.invocationCallOrder[0])
    expect(io.invoke.mock.calls.filter(([cmd]) => cmd === 'account_sync')).toHaveLength(1)
    await account.logout()
    await flush()
    expect(io.change).toHaveBeenCalledTimes(2)
  })

  it('старое событие account-ended не выводит активного B, подтверждённый выход действует', async () => {
    await account.init()
    await enter('B')
    await io.ended({ payload: 'signed_out' })
    await flush()
    expect(account.user?.id).toBe('B')
    io.invoke.mockResolvedValueOnce({ signed_in: false })
    await io.ended({ payload: 'signed_out' })
    await flush()
    expect(account.signedIn).toBe(false)
  })

  it.each(['telegram', 'link'] as const)('запоздалый вход через %s не заменяет нового владельца', async kind => {
    const slow = pending<unknown>()
    io.invoke.mockReturnValueOnce(slow.promise)
    const poll = account.poll(kind, 'fixture')
    await enter('B')
    slow.finish({ status: 'approved', user: user('A') })
    await expect(poll).resolves.toBe('rejected')
    expect(account.user?.id).toBe('B')
    expect(io.change).toHaveBeenCalledOnce()
  })

  it('поздний успешный ответ предыдущего входа не меняет владельца', async () => {
    const slow = pending<unknown>()
    io.invoke.mockReturnValueOnce(slow.promise)
    const login = account.login('A', 'fixture')
    await enter('B')
    slow.finish(user('A'))
    await expect(login).rejects.toThrow('Сессия сменилась')
    expect(account.user?.id).toBe('B')
    expect(io.change).toHaveBeenCalledOnce()
  })

  it('запоздалое завершение logout не выводит B', async () => {
    const slow = pending<void>()
    io.invoke.mockReturnValueOnce(slow.promise)
    const previous = account.logout()
    await enter('B')
    slow.finish()
    await previous
    expect(account.user?.id).toBe('B')
    expect(account.signedIn).toBe(true)
  })

  it.each(['success', 'signed_out', 'banned:{}'])('поздний /me (%s) не заменяет B', async result => {
    const slow = pending<unknown>()
    io.invoke.mockReturnValueOnce(slow.promise)
    const previous = account.refresh()
    await enter('B')
    if (result === 'success') slow.finish(user('A'))
    else slow.fail(result)
    await previous
    expect(account.user?.id).toBe('B')
    expect(account.banned).toBeNull()
  })

  it('ошибка непривязанной команды не завершает новый вход, действующий signed_out по-прежнему завершает', async () => {
    const slow = pending<unknown>()
    io.invoke.mockReturnValueOnce(slow.promise)
    const request = account.devices()
    await enter('B')
    slow.fail('signed_out')
    await expect(request).rejects.toBe('signed_out')
    expect(account.user?.id).toBe('B')
    io.invoke.mockRejectedValueOnce('signed_out')
    await account.refresh()
    expect(account.signedIn).toBe(false)
    expect(account.user).toBeNull()
  })
})


describe('Вместимость при добавлении', () => {
  const target = { ...playlist('pl_target'), track_count: 499, tracks: null, collaborators: [], owner: null }
  it('T15. Подтверждение после смены тарифа перечитывает список и отменяет всю пачку', async () => {
    const position = pending<string>()
    io.api.getSetting.mockReturnValueOnce(position.promise)
    io.api.playlist.mockResolvedValueOnce(target)
    const adding = library.addToPlaylist(target, [track('one'), track('two')])
    io.quota = true
    position.finish('start')
    await adding
    expect(io.api.playlist).toHaveBeenCalledWith(target.id)
    expect(io.api.addToPlaylist).not.toHaveBeenCalled()
    expect(io.show).toHaveBeenCalledWith('Свободных мест в плейлисте — {n}')
  })

  it('T15. Устаревшее выделение отменяет запись во время проверки', async () => {
    io.quota = true
    io.api.getSetting.mockResolvedValueOnce('start')
    const destination = pending<Playlist>()
    io.api.playlist.mockReturnValueOnce(destination.promise)
    let live = true
    const adding = library.addToPlaylist(target, [track('one')], () => live)
    await flush()
    live = false
    destination.finish(target)
    await adding
    expect(io.api.addToPlaylist).not.toHaveBeenCalled()
  })

  it('Два быстрых добавления в последнее свободное место учитывают результат первой записи', async () => {
    io.quota = true
    io.api.getSetting.mockResolvedValue('end')
    io.api.playlist.mockResolvedValueOnce(target).mockResolvedValueOnce({ ...target, track_count: 500 })
    await Promise.all(['one', 'two'].map(ref => library.addToPlaylist(target, [track(ref)])))
    expect(io.api.addToPlaylist).toHaveBeenCalledTimes(1)
    expect(io.api.addToPlaylist).toHaveBeenCalledWith(target.id, [track('one')], 'end')
  })

  it('T07. Одна транзакция и отмена только реально удалённых строк, без изменения Любимых', async () => {
    const removed = { list: 'pl_target', items: [{ item_id: 'k501', added_at: 123 }] }
    io.api.removeDuplicates.mockResolvedValueOnce(removed)
    io.api.restoreDuplicates.mockResolvedValueOnce(1)
    expect(await library.removeFromPlaylist('pl_target', ['k501', 'k501', 'gone'])).toBe(1)
    expect(io.api.removeDuplicates).toHaveBeenCalledWith('pl_target', ['k501', 'gone'])
    await io.show.mock.calls.at(-1)![2].run()
    expect(io.api.restoreDuplicates).toHaveBeenCalledWith(removed)
    expect(io.api.likedRefs).not.toHaveBeenCalled()
    expect(io.api.setLike).not.toHaveBeenCalled()
  })
})
