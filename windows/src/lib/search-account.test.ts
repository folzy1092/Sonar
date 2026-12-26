import { expect, it, vi } from 'vitest'
import { invalidateImportScope } from './import-scope'

const io = vi.hoisted(() => ({ read: vi.fn(), recent: vi.fn(), liked: vi.fn(), add: vi.fn().mockResolvedValue(undefined) }))
vi.mock('./api', () => ({ api: { searchHistory: io.read, addSearchHistory: io.add, recentTracks: io.recent, favorites: io.liked } }))
vi.mock('./settings.svelte', () => ({ settings: { mirror: vi.fn(), verifiedProfileStamp: () => 'new-session' } }))
vi.mock('./library.svelte', () => ({ library: { liked: [] } }))
const { search } = await import('../app/search.svelte')
const { autocompleteSource } = await import('../app/autocomplete-source.svelte')
const { searchHistory } = await import('./search-history.svelte')

function pending() {
  let resolve!: (x: unknown[]) => void
  const promise = new Promise<unknown[]>((res) => { resolve = res })
  return { resolve, promise }
}

it('смена сессии снимает запрос и подсказки даже при позднем ответе после повторного входа', async () => {
  const history = pending()
  const tracks = pending()
  io.read.mockReturnValueOnce(history.promise).mockResolvedValueOnce([{ kind: 'query', query: 'новый' }])
  io.liked.mockReturnValueOnce(tracks.promise).mockResolvedValueOnce([])
  io.recent.mockReturnValueOnce(tracks.promise).mockResolvedValueOnce([])
  search.forArtist('старый')
  autocompleteSource.ensure()
  invalidateImportScope()
  invalidateImportScope()
  autocompleteSource.ensure()
  await Promise.resolve()
  history.resolve([{ kind: 'query', query: 'старый' }])
  tracks.resolve([{ title: 'старый', artist: 'старый', ref: 'sc:5' }])
  await Promise.all([history.promise, tracks.promise])
  expect(search.query).toBe('')
  expect(search.artistQuery).toBeNull()
  expect(searchHistory.items.map(x => x.query)).toEqual(['новый'])
  expect(JSON.stringify(autocompleteSource.candidates)).not.toContain('старый')
  searchHistory.add({ kind: 'query', query: 'второй' })
  expect(io.add).toHaveBeenCalledWith({ kind: 'query', query: 'второй' }, 'new-session')
})

it('K08 · текущая выдача хранит строку и обе координаты только до смены запроса или фильтра', () => {
  search.clear()
  search.query = 'дорога'
  search.source = 'sc'
  search.tab = 'Треки'
  const at = search.position(false)
  Object.assign(at, { key: 'track:sc:19', top: 822, left: 41 })
  expect(search.position(false)).toBe(at)
  expect(search.position(true)).toMatchObject({ top: 0, left: 0 })
  expect(search.position(false).key).toBeUndefined()
  search.position(false).top = 42
  search.source = 'all'
  expect(search.position(false).top).toBe(0)
  search.position(false).top = 43
  search.tab = 'Артисты'
  expect(search.position(false).top).toBe(0)
  search.position(false).top = 44
  search.query = 'поле'
  expect(search.position(false).top).toBe(0)
})

it('K08 · после A → B → A тот же запрос начинается без прежней строки и позиции', () => {
  search.forArtist('Синтетика')
  expect(search.tab).toBe('Артисты')
  search.source = 'sc'
  const old = search.position(false)
  old.key = 'artist:sca:1'
  invalidateImportScope()
  invalidateImportScope()
  expect([search.query, search.source, search.tab]).toEqual(['', 'all', 'Все'])
  search.forArtist('Синтетика')
  search.source = 'sc'
  old.top = 41
  expect(search.position(false).top).toBe(0)
  expect(search.position(false).key).toBeUndefined()
  search.clear()
})

it.each(['Север', 'https://example.invalid/set', 'sonar://playlist/ABC1234'])(
  'K08 · возврат сети не переотправляет введённое онлайн %s до явного подтверждения', async value => {
    const { offline } = await import('./offline.svelte')
    search.clear()
    search.query = value
    expect(search.localOnly).toBe(false)
    offline['apply'](true, false)
    expect(search.localOnly).toBe(true)
    offline['apply'](false, false)
    // Переключение из трея передаёт событие, в отличие от начального чтения состояния.
    offline['apply'](true)
    offline['apply'](false)
    expect(search.localOnly).toBe(true)
    search.edit(value + ' ')
    expect(search.localOnly).toBe(true)
    search.submit('sc')
    expect(search.localOnly).toBe(false)
    expect(search.source).toBe('sc')
    offline['apply'](true)
    offline['apply'](false)
    expect(search.localOnly).toBe(true)
    // Явная команда «Найти в сервисах» по тому же треку.
    search.query = value
    expect(search.localOnly).toBe(false)
    search.clear()
  },
)
