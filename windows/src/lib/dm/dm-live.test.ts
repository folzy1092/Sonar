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

it('R06 скрывает диалог на всех сессиях и не возвращает его с опоздавшим ответом', async () => {
  const before = h.serverApi
  const thread = { id: 't1', peer: { username: 'mira' }, room_id: null, last: msg('m_1'), unread: 4 }
  const other = { ...thread, id: 't2', peer: { username: 'nick' }, last: null, unread: 1 }
  const pending: ((data: unknown) => void)[] = []
  const { onSocialChange } = await import('../social-change')
  const stop = onSocialChange(peer => dmLive.forgetPeer(peer))
  try {
    h.session.user.username = 'receiver'
    h.serverApi = async (_, path) => path === 'dm/threads' ? { threads: [thread, other] } : { messages: [msg('m_1')] }
    await dmLive.load()
    expect(dmLive.active).toBe('t1')
    expect(dmLive.unread).toBe(5)
    h.serverApi = () => new Promise(resolve => pending.push(resolve))
    const page = dmLive.loadThread('t1')
    const list = dmLive.load()
    const open = dmLive.open('mira')
    const edit = dmLive.replace(msg('m_1', 'изменено'))
    h.serverApi = async () => { throw new Error('offline') }
    dmLive['onLive']({ type: 'social.changed', peer: 'mira' })
    expect(dmLive.unread).toBe(1)
    expect(dmLive.threads.map(t => t.id)).toEqual(['t2'])
    expect(dmLive.names.has('mira')).toBe(false)
    expect(dmLive.active).toBe('')
    pending[0]({ messages: [msg('late')] })
    pending[1]({ threads: [thread, other] })
    pending[2]({ id: 't1' })
    pending[3](msg('m_1', 'изменено'))
    await Promise.all([page, list, expect(open).rejects.toThrow(), edit])
    dmLive['onLive']({ type: 'dm.message', message: { ...msg('late'), from: 'mira' } })
    expect(dmLive.messages).toEqual([])
    expect(dmLive.active).toBe('')
    expect(dmLive.unreadOf('t1')).toBe(0)
  } finally {
    stop()
    h.serverApi = before
  }
})

it('R06 пропущенное событие закрывает только недоступный чат и сохраняет откат в другом', async () => {
  const before = h.serverApi
  const { onSocialChange } = await import('../social-change')
  const stop = onSocialChange(peer => dmLive.forgetPeer(peer))
  try {
    h.session.user.username = 'two_threads'
    const old = { ...msg('m_previous'), thread_id: 't2', text: 'исходный' }
    const thread = { id: 't1', peer: { username: 'mira' }, room_id: null, last: msg('m_1'), unread: 0 }
    const second = { ...thread, id: 't2', peer: { username: 'lev' }, last: old }
    h.serverApi = async (_, path) => path === 'dm/threads' ? { threads: [thread, second] } : { messages: [thread.last] }
    await dmLive.load()
    let reject!: () => void
    h.serverApi = () => new Promise((_, fail) => { reject = () => fail(new Error('offline')) })
    const edit = dmLive.replace({ ...old, text: 'не отправлено' })
    h.serverApi = async (_, path) => Promise.reject(path === 'dm/threads/t1/messages' ? 'dm:unavailable' : 'offline')
    await dmLive.loadThread('t1')
    reject()
    await edit
    expect(dmLive.threads.map(t => t.id)).toEqual(['t2'])
    expect(dmLive.messages).toEqual([old])
    expect(dmLive.active).not.toBe('t1')
  } finally {
    stop()
    h.serverApi = before
  }
})
