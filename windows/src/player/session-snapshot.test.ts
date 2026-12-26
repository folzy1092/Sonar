import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { api, type Track } from '../lib/api'
import { settings } from '../lib/settings.svelte'
import { player } from './player.svelte'

function deferred<T>() {
  let resolve!: (value: T) => void, reject!: (error: Error) => void
  const promise = new Promise<T>((done, fail) => { resolve = done; reject = fail })
  return { promise, resolve, reject }
}
const a: Track = { ref:'sc:1', title:'One', artist:'A', duration_ms:60_000, artists:[], album:null,
  cover_url:null, url:null, explicit:false, available:true }
const first = 'v2-0000000000000001'
const third = 'v2-0000000000000003'
beforeEach(() => {
  Object.assign(player, { tracks:[], order:[], pos:0, snapScope:first, snapAccount:'a' })
  settings.replaceProfileOverrides({ values: [], scopeToken:first })
  vi.spyOn(api,'playerSnapshotRestored').mockResolvedValue(undefined)
  vi.spyOn(api,'playerSnapshotClear').mockResolvedValue(undefined)
})
afterEach(() => { vi.restoreAllMocks() })

it('старый ответ SQLite не сбрасывает счётчик попыток после повторного входа', async () => {
  const old = deferred<null>()
  vi.spyOn(api,'playerSnapshotLoad').mockReturnValue(old.promise)
  const read = player['resumeWriter']('a', first)
  settings.replaceProfileOverrides({ values:[], scopeToken:third })
  player['snapScope'] = third
  old.resolve(null)
  await read
  expect(api.playerSnapshotLoad).toHaveBeenCalledWith('a',first)
  expect(api.playerSnapshotRestored).not.toHaveBeenCalled()
  expect(api.playerSnapshotClear).not.toHaveBeenCalled()
})

it('завершение миграции старой очереди после A → B → A игнорируется', async () => {
  const waiting = deferred<void>(), media = deferred<boolean>()
  vi.spyOn(api,'offlineState').mockImplementation(() => { waiting.resolve(); return media.promise })
  vi.spyOn(api,'loadPlayerState').mockResolvedValue({ tracks:[a], state:{ device_id:null, ref:a.ref, context:'old',
    is_playing:false, position_ms:37_000, queue:[a.ref], queue_index:0, shuffle:false, repeat:'off', client_ts:1 } })
  const read = player['applyLegacy']('queue','a')
  await waiting.promise
  settings.replaceProfileOverrides({ values:[], scopeToken:third })
  player['snapScope'] = third
  media.resolve(false)
  await read
  expect(api.loadPlayerState).toHaveBeenCalledWith('a',first)
  expect(player.tracks).toEqual([])
})

it('снятие подтверждения сессии останавливает запись порядка, позиции и истории', async () => {
  const send = vi.spyOn(api,'savePlayerState').mockResolvedValue(undefined)
  const record = vi.spyOn(api,'recordPlay').mockResolvedValue(undefined)
  const setting = vi.spyOn(api,'setSetting').mockResolvedValue(undefined)
  Object.assign(player,{ tracks:[a], order:[0], context:'favorites', durationMs:60_000,
    startedAt:5, listenedMs:49_000, restoredUntouched:false, lastExtra:'' })
  player['saveState']()
  expect(send).toHaveBeenCalledWith(expect.objectContaining({ref:a.ref}),60_000,'a',first,expect.anything())
  expect(setting).not.toHaveBeenCalled()
  settings.replaceProfileOverrides({ values:[] })
  player['saveState']()
  player['finishPlay']()
  expect(send).toHaveBeenCalledTimes(1)
  expect(record).not.toHaveBeenCalled()
})

it.each([false,true])('загрузка предыдущих настроек не меняет новые, отказ %s', async failed => {
  const old = deferred<Record<string,unknown>>()
  vi.spyOn(api,'allSettings').mockReturnValueOnce(old.promise).mockResolvedValueOnce({ 'appearance.scale_window':125 })
  const firstRead = settings.reload()
  await settings.changeLibrary()
  if (failed) old.reject(new Error('old'))
  else old.resolve({ 'appearance.scale_window':90 })
  await firstRead
  expect(settings.get('appearance.scale_window')).toBe(125)
  expect(settings.loadFailed).toBe(false)
  expect(settings.loaded).toBe(true)
})
