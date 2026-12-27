import { mount } from 'svelte'
import { mockIPC } from '@tauri-apps/api/mocks'
import '../../src/app.css'
import Host from './Host.svelte'
import { account } from '../../src/lib/account.svelte'
import { eq } from '../../src/player/eq.svelte'
import { offline } from '../../src/lib/offline.svelte'
import { settings } from '../../src/lib/settings.svelte'
import { settingsPanel } from '../../src/pages/settings-section.svelte'

const flat = Array(12).fill(0)
const first = { id: 'first', name: 'Одинаковое имя', author_display_name: 'Аня', version: 1, gains: Array(12).fill(2), is_mine: false, created_at: 1700000000001 }
const next = { ...first, id: 'next', author_display_name: 'Олег', gains: Array(12).fill(-3), created_at: 1700000000000 }
const requests: Array<{ user: string | undefined; method: string; path: string; body: unknown }> = []
const settingWrites: unknown[] = []
let delayed: (() => void) | null = null
let hold = false
let fail = false
const responses: Array<(value: object) => void> = []

function user(id: string) {
  account.sessionGeneration++
  account.signedIn = true
  account.user = { id, username: id } as typeof account.user
}
account.server = 'https://sonar-fixture.invalid'
user('viewer1')
settings.set('general.language', 'ru')
eq.userPresets = [{ name: first.name, gains: Array(12).fill(5) }]
eq.set(flat)

mockIPC(async (cmd, input) => {
  const { method, path, body } = (input ?? {}) as { method: string; path: string; body: unknown }
  if (cmd === 'account_api') {
    requests.push({ user: account.user?.id, method, path, body })
    if (location.search === '?deep') {
      if (method !== 'GET') throw new Error('Только чтение')
      return path === 'me/subscription' ? new Promise<object>(resolve => responses.push(resolve)) : []
    }
    if (method === 'POST') return { ...first, ...body as object, id: 'mine', author_display_name: 'Свое имя', is_mine: true }
    if (method === 'DELETE') return null
    if (fail) { fail = false; throw new Error('test disconnection') }
    if (hold) {
      hold = false
      return new Promise((resolve) => {
        delayed = () => resolve({ items: [{ ...first, name: 'Устаревший ответ', id: 'old' }], next_before: null })
      })
    }
    if (location.search === '?hundred') {
      const offset = Number(new URLSearchParams(path.split('?')[1]).get('before') ?? 0)
      const size = Math.min(24, 100 - offset)
      return {
        items: Array.from({ length: size }, (_, i) => ({
          ...first, id: 'row-' + (offset + i), name: 'Ночь в городе ' + (offset + i),
          created_at: first.created_at - i - offset, is_mine: i % 2 === 0,
        })),
        next_before: offset + size < 100 ? String(offset + size) : null,
      }
    }
    return path.includes('before=') ? { items: [first, next], next_before: null } : { items: [first], next_before: 'cursor/1' }
  }
  if (cmd === 'set_setting' && String((input as { key?: string })?.key).startsWith('audio.')) settingWrites.push(input)
  return null
})

Object.assign(window, {
  fixture: {
    requests, settingWrites, eq, user, offline, settingsPanel, responses, settings,
    hold: () => { hold = true },
    fail: () => { fail = true },
    release: () => { delayed?.(); delayed = null },
    get waiting() { return !!delayed },
  },
})
mount(Host, { target: document.querySelector('#app')! })
