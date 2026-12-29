import '../../src/app.css'
import { mount } from 'svelte'
import PinShelf from '../../src/components/PinShelf.svelte'
import BlendButton from '../../src/player/BlendButton.svelte'
import EqButton from '../../src/player/EqButton.svelte'
import { player } from '../../src/player/player.svelte'
import { homeServer } from '../../src/lib/home-server.svelte'
import { settings } from '../../src/lib/settings.svelte'
import { hotkeys } from '../../src/lib/hotkeys.svelte'
import { api } from '../../src/lib/api'
import { theme } from '../../src/theme/theme.svelte'
import { remoteFlags } from '../../src/lib/remote-flags.svelte'
import { account } from '../../src/lib/account.svelte'
import TransitionSettings from '../../src/pages/settings/TransitionSettings.svelte'

api.allSettings = async () => ({})
api.setSetting = async () => {}
homeServer.load = async () => {}
const pins = ['liked', 'wave', ...Array.from({ length: 4 }, (_, i) => `scpl:${i}`)]
let toggles = 0
player.toggle = () => { toggles++ }
window.addEventListener('keydown', (event) => hotkeys.handleSpace(event), true)
window.addEventListener('keydown', (event) => hotkeys.handleKey(event))
window.addEventListener('keyup', (event) => hotkeys.handleKeyUp(event))
theme.init()
mount(PinShelf, { target: document.querySelector('#pins')!, props: { withHandoff: true } })
const sound = document.querySelector<HTMLElement>('#sound')!
sound.style.cssText = 'position:fixed; display:flex; right:12px; bottom:12px; gap:4px;'
mount(TransitionSettings, { target: document.querySelector('#audio-settings')! })
mount(BlendButton, { target: sound })
mount(EqButton, { target: sound })
Object.assign(window, { fixture: {
  settings, homeServer, toggles: () => toggles,
  // Поддельные данные стенда; реальные gates/настройки и компоненты те же, что в приложении.
  setBlendUnavailable: (off: boolean) => {
    const until = Date.now() + 60_000
    remoteFlags['apply']({ revision: 1, expires_at: until, off: off ? { blend: until } : {} })
  },
  setBlendLocked: (locked: boolean) => { account.user = locked ? { id: 'test-free', username: 'test-free' } as typeof account.user : null },
  setPins: (count: number) => settings.set('tabs.pins', pins.slice(0, count).map(ref => ({ ref, title: ref, cover: null }))),
} })
