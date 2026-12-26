import { describe, expect, it, vi } from 'vitest'

const h = vi.hoisted(() => ({
  serverApi: async (..._a: unknown[]): Promise<unknown> => null,
  liveConnected: false,
  session: { signedIn: true, user: { username: 'me' } },
}))

vi.mock('@tauri-apps/api/event', () => ({ listen: async () => () => {} }))
vi.mock('@tauri-apps/api/core', () => ({ invoke: async (cmd: string) => (cmd === 'live_connected' ? h.liveConnected : undefined) }))
vi.mock('../server-api', () => ({ serverApi: (...a: unknown[]) => h.serverApi(...a), nick: (s: string) => s }))
vi.mock('../tauri', () => ({ isTauri: true }))
vi.mock('../account.svelte', () => ({ account: h.session }))
vi.mock('../offline.svelte', () => ({ offline: { on: false } }))
vi.mock('../toast.svelte', () => ({ toast: { show: () => {} } }))
vi.mock('../api', () => ({ errorText: (e: unknown) => String(e) }))
vi.mock('../i18n.svelte', () => ({ t: (s: string) => s }))

import { clientId, dmLive, POLL_MS, upsert } from './dm-live.svelte'
import type { DMMessage } from './dm-core'

const msg = (id: string, text = 't'): DMMessage => ({ id, thread_id: 't1', from: 'me', text, attachments: [], reply_to: null, sent_at: 1, edited_at: null, deleted: false })

describe('ЛС с сервером', () => {
  it('клиентский id — в формате сервера m_…', () => {
    expect(clientId()).toMatch(/^m_[a-z0-9]{6,40}$/)
    expect(clientId()).not.toBe(clientId())
  })

  it('тот же id — замена (повтор после обрыва, правка), новый — в конец', () => {
    const a = upsert([msg('m_1')], msg('m_1', 'правка'))
    expect(a).toEqual([msg('m_1', 'правка')])
    expect(upsert(a, msg('m_2')).map((m) => m.id)).toEqual(['m_1', 'm_2'])
  })
})

describe('тост о новом сообщении', () => {
  it('имя и начало текста; без текста — что приложено', async () => {
    const { noticeText } = await import('./dm-live.svelte')
    const labels = { track: '🎵 Track', other: 'Attachment' }
    expect(noticeText(msg('m_1', 'привет'), 'Миша', labels)).toBe('Миша: привет')
    expect(noticeText({ ...msg('m_2', ''), attachments: [{ kind: 'track', ref: 'sc:1', title: 'x', artist: 'y', cover_url: null }] }, 'Миша', labels)).toBe('Миша: 🎵 Track')
    expect(noticeText(msg('m_3', 'я'.repeat(100)), 'М', labels)).toHaveLength(3 + 80 + 1)
  })
})

describe('список тредов не загрузился при живом сокете', () => {
  it('запрос упал — loadFailed, не loaded; следующий тик опроса повторяет и дотягивает список', async () => {
    vi.useFakeTimers()
    h.liveConnected = true
    h.session.user.username = 'fresh_dm'
    let down = true
    h.serverApi = async () => {
      if (down) throw new Error('net')
      return { threads: [] }
    }
    try {
      await dmLive.start()
      expect(dmLive.loaded).toBe(false)
      expect(dmLive.loadFailed).toBe(true)

      down = false
      await vi.advanceTimersByTimeAsync(POLL_MS)
      expect(dmLive.loaded).toBe(true)
      expect(dmLive.loadFailed).toBe(false)
    } finally {
      dmLive.stop()
      vi.useRealTimers()
    }
  })
})

it('потерянный ответ не повторяет запрос сам и поздний успех не меняет чужой диалог', async () => {
  const server = h.serverApi
  const me = h.session.user
  const request = vi.fn().mockRejectedValueOnce(new Error('timeout'))
  try {
    h.serverApi = request
    dmLive.active = 't1'
    const draft = msg('m_12345678')
    expect(await dmLive.send(draft)).toBe(false)
    expect(request).toHaveBeenCalledTimes(1)
    let finish!: (m: DMMessage) => void
    request.mockReturnValueOnce(new Promise<DMMessage>(resolve => { finish = resolve }))
    const sent = dmLive.send(draft)
    h.session.user = { username: 'another' }
    dmLive.messages = []
    finish(draft)
    expect(await sent).toBe(false)
    expect(dmLive.messages).toEqual([])
    expect(request.mock.calls.map(call => call[2].id)).toEqual([draft.id, draft.id])
  } finally {
    h.serverApi = server
    h.session.user = me
    dmLive.active = ''
    dmLive.messages = []
  }
})
