import '../../src/app.css'
import { mount } from 'svelte'
import Fixture from './Fixture.svelte'
import { router } from '../../src/app/router.svelte'
import { search } from '../../src/app/search.svelte'
import { friends } from '../../src/lib/friends.svelte'
import { fromServerProfile } from '../../src/lib/friends-core'
import { api } from '../../src/lib/api'
import { account, type AccountUser } from '../../src/lib/account.svelte'
import { settings } from '../../src/lib/settings.svelte'
import { offline } from '../../src/lib/offline.svelte'
import { theme } from '../../src/theme/theme.svelte'

const image = (name: string) => `https://fixture.invalid/${name}.svg`
const photo = (name: string, ref: string, file?: string) =>
  ({ name, ref, ref_verified: true, avatar_url: file ? image(file) : null, plays: 4 })
const artists = [
  { ...photo('Confirmed', 'sca:42', 'artist'), cover_url: image('not-default') },
  photo('Retry', 'sca:43', 'flaky'),
  photo('Header', 'sca:44'),
  photo('Cached', 'yma:45'),
  photo('DirectYT', 'yta:UC_Fixture', 'yt'),
  photo('DirectSP', 'spa:7dGJo4pcD2V6oG8kP0tJRR', 'sp'),
  { name: 'Unknown', ref: null, avatar_url: null, cover_url: image('cover'), plays: 3 },
  { name: 'Mislabelled', ref: 'sca:66', ref_verified: false, avatar_url: image('wrong'), cover_url: image('fallback'), plays: 2 },
  { ...photo('Fallback', 'sca:77', 'broken'), cover_url: image('backup') },
]
const raw = (username: string) => ({
  username, display_name: username === 'friend' ? 'Friend' : username,
  avatar_url: image(username === 'friend' ? 'friend' : 'broken'),
  stats: { plays: 9, total_ms: 10, tracks: 3, artists: 3, streak_days: 0 },
  top_artists: artists, friends: { count: 1, users: [{ username: 'other', display_name: 'Other', avatar_url: image('broken') }] },
})
let releaseSlow: (() => void) | null = null
let searchCalls = 0
let profileCalls = 0
const calls: { ref: string; local: boolean; scope: string }[]=[]
const response = (username: string) => fromServerProfile(raw(username))
friends.profile = async (username) => {
  profileCalls++
  return username === 'slow'
   ? new Promise((resolve) => { releaseSlow = () => resolve(response(username)) })
   : response(username)
}
friends.relation = async (username) => ({ relation: username === 'friend' ? 'friend' : 'none', request_id: null, mutual: null })
friends.taste = async () => ({ percent: 86, level: 'very', tracks: [], artists: [
  { ...artists[0], avatar_url: null }, // same *verified id*, not name alone, reuses the visible top card
  ...artists.slice(1,8),
] })
account.signedIn = true
account.user = { id: 'my-account', username: 'me', display_name: 'Viewer', avatar_url: image('viewer') } as AccountUser
settings.verifiedProfileStamp = () => 'fixture-scope'
api.artistHeader = async (ref, local, scope) => {
  calls.push({ref,local,scope})
  const card = artists.find(a=>a.ref===ref)
  if (ref==='sca:44' && !local && calls.filter(c=>c.ref===ref&&!c.local).length===1) throw Error('artist_header_temporary')
  const file = ref==='sca:44'&&!local ? 'header' : ref==='sca:43'&&!local ? 'flaky' : ref==='yma:45'&&local ? 'cached' : null
  return file && card ? {ref, name:card.name, avatar_url:image(file), followers:null, url:null} : null
}
api.setSetting = async () => {}
api.allSettings = async () => ({})
api.localSearch = async () => []
api.search = async () => []
api.searchMore = async (q) => {
  searchCalls++
  return { artists: [{ ref: 'sca:101', name: q, avatar_url: null, followers: null, url: null }], albums: [], playlists: [] }
}
Object.assign(window, { fixture: { router, search, offline, release: () => releaseSlow?.(), pending: () => !!releaseSlow,
  searchCalls: () => searchCalls, profiles:()=>profileCalls, headerCalls:()=>calls } })
theme.init()
router.go('user', 'friend')
mount(Fixture, { target: document.querySelector('#fixture')!, props:{ offlineSample:fromServerProfile(raw('fixture')).top_artists } })
