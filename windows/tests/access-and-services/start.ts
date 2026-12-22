import '../../src/app.css'
import { mount } from 'svelte'
import { mockIPC } from '@tauri-apps/api/mocks'
import { api, type Track, type ServiceCheck } from '../../src/lib/api'
import { router } from '../../src/app/router.svelte'
import { player } from '../../src/player/player.svelte'
import { library } from '../../src/lib/library.svelte'
import { account } from '../../src/lib/account.svelte'
import { theme } from '../../src/theme/theme.svelte'
import { offline } from '../../src/lib/offline.svelte'
import PlaylistPage from '../../src/pages/PlaylistPage.svelte'
import Search from '../../src/pages/Search.svelte'
import SearchBar from '../../src/app/SearchBar.svelte'
import { search } from '../../src/app/search.svelte'
import Services from '../../src/pages/settings/Services.svelte'

mockIPC(() => [], { shouldMockEvents: true })
api.allSettings = async () => ({})
theme.init()
Object.assign(window, { offline })
const target = document.getElementById('app')!
if (location.search === '?search') {
  const requests: string[] = []
  const tracks = Array.from({ length: 120 }, (_, i) => ({
    ref: 'sc:' + i, title: 'cachalot #' + (i + 1), artist: 'onda andar', artists: [], duration_ms: 100000, available: true,
  })) as Track[]
  const artists = Array.from({ length: 35 }, (_, i) => ({
    ref: 'sca:' + i, name: 'Artist ' + (i + 1), avatar_url: null, followers: null, url: null,
  }))
  api.localSearch = async () => []
  api.searchMore = async q => { requests.push(q); return { artists, playlists: [], albums: [] } }
  api.search = async q => {
    requests.push(q)
    if (q === 'late') await new Promise<void>(resolve => Object.assign(window, { release: resolve }))
    return q === 'empty' ? [] : tracks
  }
  offline.pool = async () => []
  router.go('search')
  search.source = 'sc'
  Object.assign(window, { requests, search })
  mount(SearchBar, { target })
  mount(Search, { target })
} else if (location.search === '?services') {
  const name = 'Лена'.repeat(24)
  const state = { connected: true, name, avatar_url: null }
  api.servicesStatus = async () => ({
    yandex: { ...state, premium: null }, spotify: { ...state, name: 'Anna' },
    youtube: { ...state, connected: false, name: null }, soundcloud: { ...state, name: 'Лена' },
  })
  api.checkServices = () => new Promise<ServiceCheck[]>(resolve => Object.assign(window, { finish: resolve }))
  mount(Services, { target })
} else {
  const rows = Array.from({ length: 502 }, (_, i) => ({
    item_id: String(i + 1), title: 'Song ' + (i + 1), ref: 'sc:' + (i === 500 ? 50 : i + 1),
    artist: 'Artist', artists: [], duration_ms: 90000, cover_url: null, added_at: 0, available: true,
  }))
  const calls: string[][] = []
  api.playlist = async () => ({ id: 'pl_test', name: 'Demo', tracks: rows, covers: [], owner: null, collaborators: [] }) as Awaited<ReturnType<typeof api.playlist>>
  api.removeFromPlaylist = async (_id, ids) => {
    for (const id of ids) rows.splice(rows.findIndex(row => row.item_id === id), 1)
    library.version++
  }
  const save = async (tracks: Track[]) => { calls.push(tracks.map(t => (t as Track & { item_id: string }).item_id)) }
  player.playList = player.playShuffled = player.addToQueue = save
  account.signedIn = true
  router.go('playlist', 'pl_test')
  Object.assign(window, { calls, library, router, rows })
  mount(PlaylistPage, { target })
}
