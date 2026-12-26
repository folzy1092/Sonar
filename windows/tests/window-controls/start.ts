import { mockIPC, mockWindows } from '@tauri-apps/api/mocks'
import { emit } from '@tauri-apps/api/event'
import { mount } from 'svelte'

let maximized = false
const windowActions: string[] = []
mockWindows('main')
mockIPC((cmd) => {
  if (cmd === 'plugin:window|is_maximized') return maximized
  if (cmd === 'plugin:window|toggle_maximize') {
    maximized = !maximized
    windowActions.push('maximize')
    queueMicrotask(() => void emit('tauri://resize', { width: innerWidth, height: innerHeight }))
  }
  if (cmd === 'plugin:window|minimize') windowActions.push('minimize')
  if (cmd === 'plugin:window|close') windowActions.push('close')
}, { shouldMockEvents: true })

const { default: TitleBar } = await import('../../src/app/TitleBar.svelte')
const { default: Queue } = await import('../../src/pages/settings/Queue.svelte')
const { default: Volume } = await import('../../src/player/Volume.svelte')
const { default: FullPlayer } = await import('../../src/player/FullPlayer.svelte')
const { player } = await import('../../src/player/player.svelte')
const { settings } = await import('../../src/lib/settings.svelte')
settings.set('general.language', 'ru')
settings.set('appearance.window_buttons', 'windows')
const volumeChanges: number[] = []
player.setVolume = (v) => {
  player.volume = Math.max(0, Math.min(1, v))
  volumeChanges.push(player.volume)
}
player.volume = 0.6
mount(TitleBar, { target: document.querySelector('#chrome')! })
mount(Volume, { target: document.querySelector('#mini')! })
Object.assign(window, {
  fixture: {
    volumeChanges, windowActions, setMac: () => settings.set('appearance.window_buttons', 'macos'),
    full: () => mount(FullPlayer, { target: document.body }),
    queue: () => {
      const target = document.createElement('section')
      target.id = 'queue-demo'
      document.body.append(target)
      mount(Queue, { target })
    },
  },
})
