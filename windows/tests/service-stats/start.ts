import '../../src/app.css'
import { mount } from 'svelte'
import Fixture from './Fixture.svelte'
import { api, type ServicesStatus, type Stats } from '../../src/lib/api'
import { settings } from '../../src/lib/settings.svelte'
import { themeFrom } from '../../src/theme/palette'
import { confirm } from '../../src/lib/confirm.svelte'

const connected = { connected: true, name: 'Listener', avatar_url: null }
const status = { soundcloud: connected, yandex: {...connected, premium: true}, youtube: connected, spotify: connected } as ServicesStatus
const artist = (name: string, ref: string | null, avatar_url: string | null) => ({name, ref, avatar_url, plays: 4, ms: 120000})
api.servicesStatus = async () => status
api.stats = async () => ({ period: 'all', plays: 12, tracks: 3, artists: 3, total_ms: 360000, delta_pct: null, buckets: [], streak_days: 1, peak_hour: 10, per_day: 3, fav_weekday: null, top_artist: artist('Known', 'sca:1', 'https://fixture.invalid/good.svg'), more_artists: [artist('Broken', 'sca:2', 'https://fixture.invalid/broken.svg'), artist('Unknown', null, null)], top_tracks: [] }) as Stats
api.recapPeriods = async () => ({months: [], years: []})
let disconnectCalls = 0
api.disconnectService = async () => { disconnectCalls++ }
Object.assign(window, {fixture: {
  theme: (light: boolean, cover: [number, number, number], surface: 'classic' | 'signal', lang: 'ru' | 'en' | 'de') => {
    document.documentElement.classList.toggle('light',light)
    const colors = themeFrom(cover, surface, light).vars
    for (const [k,v] of Object.entries(colors)) document.documentElement.style.setProperty(k,v)
    document.documentElement.style.setProperty('--surface-0','transparent')
    settings.set('general.language', lang)
  },
  disconnectCalls: () => disconnectCalls,
  confirm: () => confirm.current,
  answer: (yes: boolean) => confirm.answer(yes)
}})
mount(Fixture, { target: document.querySelector('#fixture')! })
