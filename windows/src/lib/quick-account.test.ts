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

it('K06 · оставляет лучшее имя среди вариантов одного ref в треках, артистах и истории', async () => {
  const variants = [track('sc:1','Север feat. X'), track('sc:1','Север')]
  quick.history = variants
  vi.mocked(api.search).mockResolvedValue(variants)
  vi.mocked(api.searchMore).mockResolvedValue({
    artists: variants.map(t => ({ ref: 'sca:1', name: t.title, avatar_url: null, followers: null, url: null })), albums: [], playlists: [],
  })
  quick.setQuery('север')
  await vi.advanceTimersByTimeAsync(300)
  const names = (id: string) => quick.sections.find(s => s.id === id)?.items.map(i => i.title)
  expect(names('tracks')).toEqual(['Север'])
  expect(names('artists')).toEqual(['Север'])
  expect(names('history')).toEqual(['Север'])
})

it('K06 · для офлайн-поиска сравнивает варианты до склейки, обычный пул сохраняет порядок', async () => {
  const a = track('local:1', 'Север feat. X')
  const b = { ...a, title: 'Север', available: true }
  vi.spyOn(api, 'offlineTracks').mockResolvedValue([a])
  vi.spyOn(api, 'localTracks').mockResolvedValue([b])
  offline['apply'](true)
  quick.setQuery('север')
  await vi.advanceTimersByTimeAsync(300)
  expect(quick.tracks.map(row => row.title)).toEqual(['Север'])
  expect(await offline.pool()).toEqual([a])
  expect(api.servicesList).not.toHaveBeenCalled()
})

it.each(['sonar://playlist/ABC1234', 'https://example.invalid/set'])('K08 · офлайн не открывает ссылку %s', async url => {
  quick.setQuery(url)
  expect(quick.sections[0].items[0].key).toBe('link')
  offline['apply'](true)
  expect(quick.sections).toEqual([])
  offline['apply'](false)
  await vi.advanceTimersByTimeAsync(500)
  expect(quick.sections[0].items[0].key).toBe('link')
  expect(api.servicesList).not.toHaveBeenCalled()
  expect(api.search).not.toHaveBeenCalled()
})

it('K08 · старое окно Ctrl+K не повторяет онлайн-поиск до явной команды', async () => {
  vi.spyOn(offline, 'pool').mockResolvedValue([])
  vi.mocked(api.search).mockResolvedValue([track('sc:1')])
  quick.setQuery('аврора')
  await vi.advanceTimersByTimeAsync(300)
  offline['apply'](true)
  offline['apply'](false)
  await vi.advanceTimersByTimeAsync(700)
  expect(api.servicesList).toHaveBeenCalledTimes(1)
  expect(quick.tracks).toEqual([])
  expect(quick.sections[0]?.items[0].title).toBe('Найти в сервисах')
  quick.run(quick.sections[0].items[0], false)
  await vi.advanceTimersByTimeAsync(300)
  expect(api.servicesList).toHaveBeenCalledTimes(2)
  expect(quick.tracks[0]?.title).toBe('Аврора')
})

it('K08 · старая команда Ctrl+K не отправляет запрос из следующего открытия', async () => {
  vi.spyOn(offline, 'pool').mockResolvedValue([])
  offline['apply'](true)
  quick.setQuery('аврора')
  offline['apply'](false)
  const stale = quick.sections[0].items[0]
  quick.hide()
  quick.show()
  offline['apply'](true)
  quick.setQuery('маяк')
  offline['apply'](false)
  quick.run(stale, false)
  await vi.advanceTimersByTimeAsync(500)
  expect(api.servicesList).not.toHaveBeenCalled()
  expect(quick.query).toBe('маяк')
})

it('K08 · ссылка прошлого открытия не закрывает и не заменяет текущее окно', async () => {
  const { search } = await import('../app/search.svelte')
  search.clear()
  quick.setQuery('https://example.invalid/old')
  const old = quick.sections[0].items[0]
  quick.hide()
  quick.show()
  quick.setQuery('https://example.invalid/new')
  quick.run(old, false)
  await vi.advanceTimersByTimeAsync(20)
  expect(quick.open).toBe(true)
  expect(search.query).toBe('')
  expect(quick.query).toBe('https://example.invalid/new')
  quick.run(quick.sections[0].items[0], false)
  quick.show()
  await vi.advanceTimersByTimeAsync(20)
  expect(search.query).toBe('')
  expect(quick.open).toBe(true)
})

it('обычный Enter по тексту не запускает одноимённую команду и сохраняет офлайн-намерение', async () => {
  quick.setQuery('Играть')
  expect(quick.sections[0].items[0].key).toBe('all-results')
  expect(quick.sections.flatMap(s => s.items).some(i => i.key === 'action:toggle')).toBe(true)
  offline.on = true
  vi.spyOn(offline, 'pool').mockResolvedValue([track('local:1')])
  quick.setQuery('Аврора')
  await vi.advanceTimersByTimeAsync(350)
  const rows = quick.sections.flatMap(s => s.items)
  expect(rows[0].key).toBe('all-results')
  expect(rows.some(i => i.hint === 'play')).toBe(true)
})
