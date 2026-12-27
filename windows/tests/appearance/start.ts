// Настоящее окно и хранилище Svelte. Вместо нативной базы — записи только этой вкладки.
import '../../src/app.css'
import { mount } from 'svelte'
import App from '../../src/App.svelte'
import { api } from '../../src/lib/api'
import { settings } from '../../src/lib/settings.svelte'
import { theme } from '../../src/theme/theme.svelte'
import { settingsPanel } from '../../src/pages/settings-section.svelte'
import { updater } from '../../src/lib/updater.svelte'
import { home } from '../../src/pages/home-data.svelte'
import { homeServer } from '../../src/lib/home-server.svelte'
import { mixes } from '../../src/pages/mixes.svelte'
import { player } from '../../src/player/player.svelte'

const writes: string[] = []
const stored = JSON.parse(sessionStorage.getItem('appearance') || '{}')
api.allSettings = async () => {
  if (location.search === '?error') throw new Error('База не ответила')
  return { 'general.language': 'ru', 'general.restore': 'none', ...stored }
}
api.setSetting = async (key, value) => {
  writes.push(key)
  stored[key] = value
  sessionStorage.setItem('appearance', JSON.stringify(stored))
}
api.likedRefs = async () => []
api.playlists = async () => []
updater.auto = home.load = home.loadSimilar = homeServer.load = mixes.load = async () => {}
Object.assign(window, { audit: { settings, theme, settingsPanel, player, writes } })
mount(App, { target: document.querySelector('#app')! })
