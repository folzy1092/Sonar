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
mount(BlendButton, { target: sound })
mount(EqButton, { target: sound })
Object.assign(window, { fixture: {
  settings, homeServer, toggles: () => toggles,
  setPins: (count: number) => settings.set('tabs.pins', pins.slice(0, count).map(ref => ({ ref, title: ref, cover: null }))),
} })
