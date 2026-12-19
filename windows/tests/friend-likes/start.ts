import { mount } from 'svelte'
import '../../src/app.css'
import Host from './Host.svelte'
import { router } from '../../src/app/router.svelte'
import { player } from '../../src/player/player.svelte'
import { friends } from '../../src/lib/friends.svelte'
import { account } from '../../src/lib/account.svelte'
import { trackMenu } from '../../src/lib/menu.svelte'
import { settings } from '../../src/lib/settings.svelte'
import type { PublicTrack } from '../../src/lib/public-profile'

const track = (n: number): PublicTrack => ({ ref: 'sc:' + n, title: 'Track ' + n, artist: 'Example', duration_ms: 1000, cover_url: null })
const first = { count: 3, next: 2, tracks: [track(1), track(2)] }
const last = { count: 3, next: null, tracks: [track(3)] }
const denied = new Set<string>()
let delayed: ((value: typeof first) => void) | null = null
let hold = false
const requests: Array<[string | undefined, string, number]> = []
const plays: unknown[] = []
friends.likes = async (username, after) => {
  requests.push([account.user?.id, username, after])
  if (denied.has(account.user?.id ?? '')) throw 'Раздел закрыт'
  if (hold) {
    hold = false
    return new Promise((resolve) => { delayed = resolve })
  }
  return after ? last : first
}
player.playList = async (tracks, offset, context) => { plays.push(['play', tracks.map(x => x.ref), offset, context]) }
player.playShuffled = async (tracks, context) => { plays.push(['shuffle', tracks.map(x => x.ref), context]) }
player.addToQueue = async (tracks) => { plays.push(['queue', tracks.map(x => x.ref)]) }

function user(id: string) {
  account.sessionGeneration++
  account.signedIn = true
  account.user = { id, username: id } as typeof account.user
}
user('viewer1')
settings.set('queue.add_following', true)
router.go('user', 'anya')
Object.assign(window, {
  fixture: {
    router, requests, plays, user, trackMenu, denied,
    hold: () => { hold = true },
    release: () => { delayed?.(first); delayed = null },
    get waiting() { return !!delayed },
  },
})
mount(Host, { target: document.querySelector('main')! })
