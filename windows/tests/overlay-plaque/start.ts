import { mockIPC, mockWindows } from '@tauri-apps/api/mocks'
import { emit, listen } from '@tauri-apps/api/event'
import { mount } from 'svelte'

mockWindows('overlay')
mockIPC(() => undefined, { shouldMockEvents: true })
const { default: MiniWindow } = await import('../../src/app/MiniWindow.svelte')
const commands: string[] = []
await listen<string>('mini:cmd', ({ payload }) => commands.push(payload))
mount(MiniWindow, { target: document.querySelector('#plaque')!, props: { kind: 'overlay' } })
const apply = async (mode: 'island' | 'card', scale: number) => {
  await emit('overlay:look', { mode, scale, shape: 'rounded', opacity: 94 })
  await emit('mini:state', { title: 'A very long title with enough text to require ellipsis', artist: 'Long artist name', cover_url: null, playing: true, liked: false, has: true })
}
Object.assign(window, { fixture: { apply, commands } })
