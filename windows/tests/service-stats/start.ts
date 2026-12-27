import '../../src/app.css'
import { mount } from 'svelte'
import Fixture from './Fixture.svelte'
import { api, type ServiceCheck, type ServicesStatus, type Stats } from '../../src/lib/api'
import { settings } from '../../src/lib/settings.svelte'
import { themeFrom } from '../../src/theme/palette'
import { offline } from '../../src/lib/offline.svelte'
import { confirm } from '../../src/lib/confirm.svelte'

const connected = { connected: true, name: 'Listener', avatar_url: null }
const status = { soundcloud: connected, yandex: {...connected, premium: true}, youtube: connected, spotify: connected } as ServicesStatus
const artist = (name: string, ref: string | null, avatar_url: string | null) => ({name, ref, avatar_url, plays: 4, ms: 120000})
const scenario = new URLSearchParams(location.search).get('state')
let respond: (() => void) | undefined
let statusCalls = 0
if (scenario === 'mixed') {
  status.soundcloud = { ...connected, reauth_required: true }
  status.youtube = { ...connected, connected: false, name: null }
  status.yandex = { ...connected, name: 'Lang'.repeat(20), premium: true }
  status.spotify = { ...connected, premium: false }
}
if (scenario === 'expired') status.yandex = { ...connected, premium: true, reauth_required: true }
if (scenario === 'without') status.yandex = { ...connected, premium: false }
if (scenario === 'unknown') status.yandex = { ...connected, premium: null }
if (scenario === 'signed-out') status.yandex = { ...connected, connected: false, name: null, premium: true }
api.servicesStatus = async () => {
  if (++statusCalls === 1 && scenario === 'error') throw new Error('timeout')
  if (scenario === 'loading') await new Promise<void>(resolve => { respond = resolve })
  return status
}
let checks: ServiceCheck[] = []
let wait = false
api.checkServices = async () => {
  if (wait) await new Promise<void>(resolve => { respond = resolve })
  return checks
}
let keyCalls = 0
api.connectServiceKey = async () => { keyCalls++; return { ...connected, name: 'Manual listener' } }
let loginCalls = 0
api.loginService = async () => { loginCalls++; return { ...connected, name: 'New listener' } }
api.stats = async () => ({ period: 'all', plays: 12, tracks: 3, artists: 3, total_ms: 360000, delta_pct: null, buckets: [], streak_days: 1, peak_hour: 10, per_day: 3, fav_weekday: null, top_artist: artist('Known', 'sca:1', 'https://fixture.invalid/good.svg'), more_artists: [artist('Broken', 'sca:2', 'https://fixture.invalid/broken.svg'), artist('Unknown', null, null)], top_tracks: [] }) as Stats
api.recapPeriods = async () => ({months: [], years: []})
let disconnectCalls = 0
api.disconnectService = async () => { disconnectCalls++ }
Object.assign(window, {fixture: {
  theme: (light: boolean, cover: [number, number, number], surface: 'classic' | 'signal', lang: 'ru' | 'en' | 'uk' | 'es' | 'de' | 'pl') => {
    document.documentElement.classList.toggle('light',light)
    const colors = themeFrom(cover, surface, light).vars
    for (const [k,v] of Object.entries(colors)) document.documentElement.style.setProperty(k,v)
    document.documentElement.style.setProperty('--surface-0','transparent')
    settings.set('general.language', lang)
  },
  offline: (on: boolean) => { offline.on = on },
  checks: (rows: ServiceCheck[], delay = false) => { checks = rows; wait = delay; respond = undefined },
  ready: () => !!respond,
  reply: () => respond?.(),
  keyCalls: () => keyCalls,
  loginCalls: () => loginCalls,
  disconnectCalls: () => disconnectCalls,
  confirm: () => confirm.current,
  answer: (yes: boolean) => confirm.answer(yes)
}})
mount(Fixture, { target: document.querySelector('#fixture')! })
