import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { api, type Track } from './api'
import { accountScopeChanged } from './library-scope'
import { offline } from './offline.svelte'
import { library } from './library.svelte'
import { quick } from './quick.svelte'

const track = (ref: string, title = 'Аврора') => ({ ref, title, artist:'Студия' } as Track)
function pending() {
  let resolve!: (value: Track[]) => void
  const promise = new Promise<Track[]>(r => { resolve = r })
  return { resolve, promise }
}

beforeEach(() => {
  vi.useFakeTimers()
  vi.spyOn(library, 'load').mockResolvedValue(undefined)
  vi.spyOn(api, 'recentTracks').mockResolvedValue([])
  vi.spyOn(api, 'servicesList').mockResolvedValue([{ id:'sc', connected:true }] as never)
  vi.spyOn(api, 'searchMore').mockResolvedValue({ artists:[], albums:[], playlists:[] })
  vi.spyOn(api, 'search').mockResolvedValue([])
  quick.show()
})
afterEach(() => {
  quick.hide()
  offline.on = false
  vi.restoreAllMocks()
  vi.useRealTimers()
})

it('ответ на прошлый запрос не меняет новую выдачу', async () => {
  const old = pending()
  vi.mocked(api.search).mockReturnValueOnce(old.promise).mockResolvedValueOnce([track('sc:2')])
  quick.setQuery('старый')
  await vi.advanceTimersByTimeAsync(260)
  quick.setQuery('новый')
  await vi.advanceTimersByTimeAsync(260)
  old.resolve([track('sc:1')])
  await vi.advanceTimersByTimeAsync(20)
  expect(quick.tracks.map(t => t.ref)).toEqual(['sc:2'])
})

it('ответ каталога после A → B → A не переносит строки и запрос в новую сессию', async () => {
  const old = pending()
  vi.mocked(api.search).mockReturnValueOnce(old.promise)
  quick.setQuery('аврора')
  await vi.advanceTimersByTimeAsync(260)
  accountScopeChanged(true)
  accountScopeChanged(true)
  old.resolve([track('sc:1')])
  await vi.advanceTimersByTimeAsync(20)
  expect(quick.tracks).toEqual([])
  expect(quick.query).toBe('')
  expect(quick.open).toBe(false)
})

it('поздняя история прошлого открытия не заменяет свежую', async () => {
  const old = pending()
  vi.mocked(api.recentTracks).mockReturnValueOnce(old.promise).mockResolvedValueOnce([track('sc:2')])
  quick.hide()
  quick.show()
  quick.hide()
  quick.show()
  await Promise.resolve()
  old.resolve([track('sc:1')])
  await vi.advanceTimersByTimeAsync(10)
  expect(quick.history.map(t => t.ref)).toEqual(['sc:2'])
})

it('офлайн работает только по доступной библиотеке', async () => {
  offline.on = true
  vi.spyOn(offline, 'pool').mockResolvedValue([track('local:1')])
  quick.setQuery('авроар')
  await vi.advanceTimersByTimeAsync(350)
  expect(api.servicesList).not.toHaveBeenCalled()
  expect(api.search).not.toHaveBeenCalled()
  expect(quick.tracks.map(t => t.ref)).toEqual(['local:1'])
})

it('точное название выше близкого в выдаче быстрого окна', async () => {
  vi.mocked(api.search).mockResolvedValue([track('sc:1', 'Аврора 2026'), track('sc:2')])
  quick.setQuery('Аврора')
  await vi.advanceTimersByTimeAsync(270)
  expect(quick.tracks.map(t => t.ref)).toEqual(['sc:2','sc:1'])
})

it('принятая подсказка инициирует один исходный запрос, история не уходит провайдеру', async () => {
  vi.mocked(api.search).mockResolvedValue([track('sc:2')])
  quick.setQuery('авроар')
  await vi.advanceTimersByTimeAsync(270)
  expect(vi.mocked(api.search).mock.calls.map(args => args[0])).toEqual(['авроар'])
})

it.each([80, 320])('возврат сети через %i мс не отправляет запрос Ctrl+K из офлайна', async delay => {
  offline.on = true
  vi.spyOn(offline, 'pool').mockResolvedValue([track('local:1')])
  quick.setQuery('авроар')
  await vi.advanceTimersByTimeAsync(delay)
  offline['apply'](false)
  await vi.advanceTimersByTimeAsync(700)
  expect(api.servicesList).not.toHaveBeenCalled()
  expect(api.search).not.toHaveBeenCalled()
  expect(quick.tracks.map(t => t.ref)).toEqual(['local:1'])
  quick.setQuery('аврора')
  await vi.advanceTimersByTimeAsync(300)
  expect(api.search).toHaveBeenCalled()
})
