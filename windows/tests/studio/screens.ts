// Только стенд. Те же компоненты App, Home, SidePane, FullPlayer, одни и те же данные во всех вариантах.
import '../full-player-polish/start'
import { wave } from '../../src/player/my-wave.svelte'
import { updater } from '../../src/lib/updater.svelte'
import { router } from '../../src/app/router.svelte'
import { sidePane } from '../../src/app/side-pane.svelte'
import { home } from '../../src/pages/home-data.svelte'
import { mixes } from '../../src/pages/mixes.svelte'
import { theme, coverInfo } from '../../src/theme/theme.svelte'
import { player } from '../../src/player/player.svelte'
import { lyrics } from '../../src/lyrics/lyrics.svelte'
import { account } from '../../src/lib/account.svelte'
import { settings } from '../../src/lib/settings.svelte'
import { rows } from '../../../shared/studio/library.mjs'
import './study.css'

const sets = [
  ['#6a301f','#ee7647','#ffd995','#231926'], ['#0a213a','#236d91','#9cebd0','#19243a'],
  ['#282339','#7f6690','#f0bbc3','#221d27'], ['#12282c','#3c8c79','#dbdbb9','#0e2526'],
  ['#491535','#bc393c','#ffb792','#2e131d'], ['#364061','#9eacca','#ebeeec','#161e38'],
]
function art(i: number) {
  const [base, mid, sun, ink] = sets[i % sets.length]
  const svg = `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 500 500" width="500" height="500">
  <defs><linearGradient id="s" x2="0%" y2="100%"><stop stop-color="${base}"/><stop offset=".65" stop-color="${mid}"/><stop offset="1" stop-color="${sun}"/></linearGradient></defs>
  <rect width="500" height="500" fill="url(#s)"/>
  <circle cx="${325-i%4*56}" cy="${205+i%3*28}" r="${95+i%5*20}" fill="${sun}"/>
  ${Array.from({length: 7}, (_, n) => `<path d="M-1 ${165+n*41} Q${95+i%3*90} ${130+n*74+i%3*70} 317 ${271+n*25} T501 ${185+n*44}V500H0Z" fill="${ink}" opacity="${0.32+n/12}"/>`).join('')}
  ${Array.from({length: 40}, (_, n) => `<path d="M${(n*79)%452} ${350+3.6*n}h${30+n%7*11}" stroke="${sun}" opacity=".22"/>`).join('')}
  </svg>`
  return 'data:image/svg+xml,' + encodeURIComponent(svg)
}

const artSet = Array.from({ length: 12 }, (_, i) => art(i))
const client = window as any
client.studio = {
  theme, coverInfo, wave, updater, router, account,
  setup(cool = false, long = false) {
    client.fixture.setup('dark')
    sidePane.close()
    settings.set('appearance.animations', false)
    settings.set('appearance.cover_theme', true)
    settings.set('general.language', long ? 'de' : 'ru')
    const items = [...rows(100)].slice(0, 40).map(({ track }, i) => ({ ...track, cover_url: artSet[(i + Number(cool)) % 12] }))
    if (long) items[0].title = items[36].title
    settings.set('tabs.pins', [
      {ref: 'liked', title: '', cover: null},
      ...items.slice(2,5).map((t,i) => ({ref: 'scpl:'+ (88+i), title: ['Пешком по городу', 'Для дороги', 'Дома'][i], cover:t.cover_url})),
    ])
    player.tracks = items
    player.order = items.map((_, i) => i)
    player.pos = 0
    player.positionMs = 63000
    player.playing = false
    home.mix = items.slice(2, 11)
    home.recent = items.slice(0, 10)
    home.similar = items.slice(5, 16)
    home.releases = items.slice(6, 17).map((t, i) => ({ ...t, ref: 'scal:' + (200 + i), released: new Date().toISOString().slice(0,10), track_count: i+4 }))
    mixes.capsule = items.slice(6, 14)
    mixes.newTracks = items.slice(4, 12)
    mixes.fresh = items.slice(8, 16)
    mixes.like = items.slice(1, 9)
    const html = document.documentElement
    html.style.setProperty('--study-art', 'url("' + items[0].cover_url + '")')
    lyrics.view = 'cover'
  },
  layout(which: string) { document.documentElement.dataset.study = which },
  queue() { if (!sidePane.open) sidePane.toggle('queue'); sidePane.pick('queue') },
  empty() {
    home.mix = []; home.recent = []; home.similar = []; home.releases = []
    mixes.capsule = []; mixes.newTracks = []; mixes.fresh = []; mixes.like = []
  },
}
