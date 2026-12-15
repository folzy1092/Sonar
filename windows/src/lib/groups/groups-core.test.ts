import { describe, expect, it } from 'vitest'
import { chatOf, groupThread, isGroupThread, lockOf, parseGroupMessage, parseGroups, safeThread, threadOf } from './groups-core'

const msg = (over: Record<string, unknown> = {}) => ({ id: 'm_1', chat_id: 'public', from: 'mira', author: { username: 'mira', display_name: 'Мира', avatar_url: null, deep: true }, text: 'привет', attachments: [{ kind: 'track', ref: 'sc:1', title: 'T', artist: 'A', cover_url: null }, { kind: 'room', room_id: 'r' }], reply_to: null, sent_at: 5, edited_at: null, deleted: false, ...over })

describe('групповые чаты', () => {
  it('сообщение — в вид ЛС с тредом g:<чат>, только треки из вложений', () => {
    const r = parseGroupMessage(msg())!
    expect(r.message.thread_id).toBe('g:public')
    expect(r.message.attachments).toHaveLength(1)
    expect(r.author?.display_name).toBe('Мира')
    expect(r.author?.deep).toBe(true)
    expect(parseGroupMessage({ id: 'x' })).toBeNull()
  })

  it('список: неизвестные чаты пропускаем, порядок — Общий, Deep', () => {
    const g = parseGroups({ chats: [{ id: 'deep', can_write: true }, { id: 'zzz' }, { id: 'public', can_write: true, unread: 2, last: msg() }], muted: false, muted_until: null })!
    expect(g.chats.map((c) => c.id)).toEqual(['public', 'deep'])
    expect(g.chats[0].last?.text).toBe('привет')
    expect(g.chats[0].title).toBe('Общий')
    expect(parseGroups(null)).toBeNull()
  })

  it('кто может писать: мут', () => {
    const g = parseGroups({ chats: [{ id: 'public', can_write: true }, { id: 'deep', can_write: true }] })!
    expect(lockOf(g.chats[0], { muted: false, muted_until: null }, 10)).toBeNull()
    expect(lockOf(g.chats[1], { muted: false, muted_until: null }, 10)).toBeNull()
    expect(lockOf(g.chats[0], { muted: true, muted_until: 20 }, 10)).toEqual({ kind: 'muted', until: 20 })
    expect(lockOf(g.chats[0], { muted: true, muted_until: 5 }, 10)).toBeNull()          // мут истёк
    expect(lockOf(g.chats[0], { muted: true, muted_until: null }, 10)).toEqual({ kind: 'muted', until: null })
  })

  it('id тредов', () => {
    expect(threadOf('deep')).toBe('g:deep')
    expect(isGroupThread('g:deep') && !isGroupThread('t_abc')).toBe(true)
    expect(chatOf('g:deep')).toBe('deep')
    expect(groupThread({ id: 'public', title: '', last: null, unread: 0, my_read_at: 7, can_write: true }).my_read_at).toBe(7)
  })
})

describe('старый чат «news» (убран с сервера)', () => {
  it('id из кэша или настроек сбрасывается на public, в список и счётчик не попадает', () => {
    expect(safeThread('g:news')).toBe('g:public')
    expect(safeThread('g:deep')).toBe('g:deep')
    expect(safeThread('t_dm')).toBe('t_dm')
    expect(safeThread('')).toBe('')
    const g = parseGroups({ chats: [{ id: 'news', unread: 9 }, { id: 'public', unread: 1 }, { id: 'deep', unread: 2 }] })!
    expect(g.chats.map((c) => c.id)).toEqual(['public', 'deep'])
    expect(g.chats.reduce((n, c) => n + c.unread, 0)).toBe(3)
  })
})

describe('групповые чаты: что видно и что непрочитано', () => {
  const m = (id: string, thread: string, from: string, at: number, deleted = false) => ({ id, thread_id: thread, from, text: 'x', attachments: [], reply_to: null, sent_at: at, edited_at: null, deleted })
  const chat = (id: 'public' | 'deep', unread = 0, read = 0) => ({ id, title: '', last: null, unread, my_read_at: read, can_write: true })

  it('история пропавшего чата (кончилась подписка) не видна', async () => {
    const { visibleMessages } = await import('./groups-core')
    const all = [m('1', 'g:public', 'a', 1), m('2', 'g:deep', 'a', 2), m('3', 't_dm', 'a', 3)]
    expect(visibleMessages(all, [chat('public')]).map((x) => x.id)).toEqual(['1'])
  })

  it('непрочитанные: сервер или живые после «прочитано», своё и удалённое не считаем', async () => {
    const { unreadIn } = await import('./groups-core')
    const all = [m('1', 'g:public', 'a', 5), m('2', 'g:public', 'me', 6), m('3', 'g:public', 'a', 7, true), m('4', 'g:public', 'a', 8)]
    expect(unreadIn(chat('public', 0, 4), all, 'me')).toBe(2)
    expect(unreadIn(chat('public', 5, 100), all, 'me')).toBe(5)
  })

  it('«прочитано до» не раньше последнего сообщения (часы ПК отстают)', async () => {
    const { readAt } = await import('./groups-core')
    expect(readAt([m('1', 'g:public', 'a', 900)], 'g:public', 500)).toBe(900)
    expect(readAt([m('1', 'g:deep', 'a', 900)], 'g:public', 500)).toBe(500)
  })
})
