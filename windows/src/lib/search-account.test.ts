import { expect, it, vi } from 'vitest'
import { invalidateImportScope } from './import-scope'

const io = vi.hoisted(() => ({ read: vi.fn(), recent: vi.fn(), liked: vi.fn(), add: vi.fn().mockResolvedValue(undefined) }))
vi.mock('./api', () => ({ api: { searchHistory: io.read, addSearchHistory: io.add, recentTracks: io.recent, favorites: io.liked } }))
vi.mock('./settings.svelte', () => ({ settings: { verifiedProfileStamp: () => 'new-session' } }))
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
