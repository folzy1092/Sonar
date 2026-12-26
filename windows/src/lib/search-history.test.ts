import { expect, it, vi } from 'vitest'
import { searchHistory, type SearchEntry } from './search-history.svelte'

const mocks = vi.hoisted(() => ({ session: { sessionGeneration: 1 }, load: vi.fn() }))
vi.mock('./account.svelte', () => ({ account: mocks.session }))
vi.mock('./api', () => ({ api: { searchHistory: mocks.load, addSearchHistory: async () => {}, clearSearchHistory: async () => {} } }))

it('поздняя история не отменяет очистку, свежую запись или смену аккаунта', async () => {
  for (const change of ['clear', 'add', 'session']) {
    await searchHistory.clear()
    let finish!: (rows: SearchEntry[]) => void
    mocks.load.mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
    const loading = searchHistory.load(true)
    if (change === 'clear') await searchHistory.clear()
    if (change === 'add') searchHistory.add({ kind: 'query', query: 'сейчас' })
    if (change === 'session') mocks.session.sessionGeneration++
    finish([{ kind: 'query', query: 'раньше' }])
    await loading
    expect(searchHistory.items.map(x => x.query)).toEqual(change === 'add' ? ['сейчас'] : [])
  }
})
