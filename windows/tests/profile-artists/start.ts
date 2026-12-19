import '../../src/app.css'
import { mount } from 'svelte'
import Fixture from './Fixture.svelte'
import { router } from '../../src/app/router.svelte'
import { search } from '../../src/app/search.svelte'
import { friends } from '../../src/lib/friends.svelte'
import { fromServerProfile } from '../../src/lib/friends-core'
import { api } from '../../src/lib/api'
import { account, type AccountUser } from '../../src/lib/account.svelte'
import { offline } from '../../src/lib/offline.svelte'
import { theme } from '../../src/theme/theme.svelte'

const image = (name: string) => `https://fixture.invalid/${name}.svg`
const artists = [
  { name: 'Confirmed', ref: 'sca:42', ref_verified: true, avatar_url: image('artist'), cover_url: image('not-default'), plays: 4 },
  { name: 'Unknown', ref: null, avatar_url: null, cover_url: image('cover'), plays: 3 },
  { name: 'Fallback', ref: 'sca:77', ref_verified: true, avatar_url: image('broken'), cover_url: image('backup'), plays: 1 },
  { name: 'Mislabelled', ref: 'sca:66', avatar_url: image('broken'), cover_url: image('fallback'), plays: 2 },
]
const raw = (username: string) => ({
  username, display_name: username === 'friend' ? 'Friend' : username,
  avatar_url: image(username === 'friend' ? 'friend' : 'broken'),
  stats: { plays: 9, total_ms: 10, tracks: 3, artists: 3, streak_days: 0 },
  top_artists: artists, friends: { count: 1, users: [{ username: 'other', display_name: 'Other', avatar_url: image('broken') }] },
})
let releaseSlow: (() => void) | null = null
let searchCalls = 0
const response = (username: string) => fromServerProfile(raw(username))
friends.profile = async (username) => username === 'slow'
  ? new Promise((resolve) => { releaseSlow = () => resolve(response(username)) })
  : response(username)
friends.relation = async (username) => ({ relation: username === 'friend' ? 'friend' : 'none', request_id: null, mutual: null })
friends.taste = async () => ({ percent: 86, level: 'very', tracks: [], artists: [
  { name: 'Confirmed', ref: null, avatar_url: null, plays: 4 },
  { name: 'Unknown', ref: null, avatar_url: null, plays: 3 },
] })
account.signedIn = true
account.user = { id: 'my-account', username: 'me', display_name: 'Viewer', avatar_url: image('viewer') } as AccountUser
api.setSetting = async () => {}
api.allSettings = async () => ({})
api.localSearch = async () => []
api.search = async () => []
api.searchMore = async (q) => {
  searchCalls++
  return { artists: [{ ref: 'sca:101', name: q, avatar_url: null, followers: null, url: null }], albums: [], playlists: [] }
}
Object.assign(window, { fixture: { router, search, offline, release: () => releaseSlow?.(), pending: () => !!releaseSlow, searchCalls: () => searchCalls } })
theme.init()
router.go('user', 'friend')
mount(Fixture, { target: document.querySelector('#fixture')! })
