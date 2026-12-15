// Групповые чаты «Общий», «Deep» (COMMUNITY Э4, API.md «Групповые чаты»): сервер держит два чата с
// фиксированными id; клиент показывает их той же перепиской, что ЛС (`ChatView`), поэтому сообщения переводятся в вид
// `DMMessage` с тредом `g:<chat>`. Без Svelte — с тестами; iPhone — `Core/Community/GroupsCore.swift` (менять в обоих).
import type { DMAttachment, DMMessage, DMThread } from '../dm/dm-core'

export type GroupId = 'public' | 'deep'
export const GROUP_IDS: GroupId[] = ['public', 'deep']
export const GROUP_PREFIX = 'g:'

export interface GroupAuthor {
  username: string
  display_name: string
  avatar_url: string | null
  deep: boolean
}
export interface GroupChat {
  id: GroupId
  title: string
  last: DMMessage | null
  unread: number
  my_read_at: number
  can_write: boolean
}
export interface GroupsState {
  chats: GroupChat[]
  /** Мут в групповых чатах: `until` — мс, `null` при `muted` — навсегда. */
  muted: boolean
  muted_until: number | null
}

export const threadOf = (chat: string) => GROUP_PREFIX + chat
export const isGroupThread = (thread: string) => thread.startsWith(GROUP_PREFIX)
export const chatOf = (thread: string) => thread.slice(GROUP_PREFIX.length)

/** Чат известен клиенту: старый id (например, убранный чат из прошлых версий) — нет. */
export const isGroupId = (chat: string): chat is GroupId => (GROUP_IDS as string[]).includes(chat)

/** Тред чата с неизвестным id (старый кэш, настройки) сбрасывается на «Общий»; личные треды и известные чаты — как есть. */
export const safeThread = (thread: string) => (isGroupThread(thread) && !isGroupId(chatOf(thread)) ? threadOf('public') : thread)

/** Названия — свои, по id (сервер присылает русские): ключи перевода. */
export const GROUP_TITLES: Record<GroupId, string> = { public: 'Общий', deep: 'Deep' }

const str = (v: unknown) => (typeof v === 'string' ? v : '')
const num = (v: unknown) => (typeof v === 'number' && Number.isFinite(v) ? v : 0)

function attachments(v: unknown): DMAttachment[] {
  const out: DMAttachment[] = []
  for (const a of Array.isArray(v) ? v : []) {
    const o = a as Record<string, unknown>
    if (o?.kind === 'track' && str(o.ref)) out.push({ kind: 'track', ref: str(o.ref), title: str(o.title), artist: str(o.artist), cover_url: str(o.cover_url) || null })
  }
  return out
}

/** Сообщение группы с сервера → вид ЛС (`thread_id = g:<chat>`) + автор (имя и аватар для ленты). */
export function parseGroupMessage(raw: unknown): { message: DMMessage; author: GroupAuthor | null } | null {
  if (!raw || typeof raw !== 'object') return null
  const o = raw as Record<string, unknown>
  const id = str(o.id)
  const chat = str(o.chat_id)
  if (!id || !chat) return null
  const a = o.author && typeof o.author === 'object' ? (o.author as Record<string, unknown>) : null
  const from = str(o.from) || str(a?.username)
  return {
    message: {
      id,
      thread_id: threadOf(chat),
      from,
      text: str(o.text),
      attachments: attachments(o.attachments),
      reply_to: str(o.reply_to) || null,
      sent_at: num(o.sent_at),
      edited_at: typeof o.edited_at === 'number' ? o.edited_at : null,
      deleted: o.deleted === true,
    },
    author: a && str(a.username) ? { username: str(a.username), display_name: str(a.display_name) || str(a.username), avatar_url: str(a.avatar_url) || null, deep: a.deep === true } : null,
  }
}

/** Ответ `GET /groups`. Неизвестные чаты (сервер добавил новый) пропускаем — у клиента нет для них названия. */
export function parseGroups(raw: unknown): GroupsState | null {
  if (!raw || typeof raw !== 'object') return null
  const r = raw as Record<string, unknown>
  const chats: GroupChat[] = []
  for (const c of Array.isArray(r.chats) ? r.chats : []) {
    const o = c as Record<string, unknown>
    const id = str(o?.id)
    if (!isGroupId(id)) continue
    chats.push({ id, title: GROUP_TITLES[id], last: parseGroupMessage(o.last)?.message ?? null, unread: num(o.unread), my_read_at: num(o.my_read_at), can_write: o.can_write === true })
  }
  chats.sort((a, b) => GROUP_IDS.indexOf(a.id) - GROUP_IDS.indexOf(b.id))
  return { chats, muted: r.muted === true, muted_until: typeof r.muted_until === 'number' ? r.muted_until : null }
}

/** Тред для `ChatView`: у групп нет собеседника и «прочитано» собеседником. */
export function groupThread(c: GroupChat): DMThread {
  return { id: threadOf(c.id), peer: null, room_id: null, peer_read_at: 0, my_read_at: c.my_read_at }
}

export type Lock = { kind: 'muted'; until: number | null } | null

/** Почему писать нельзя: мут — до срока (истёк — можно). */
export function lockOf(c: GroupChat | undefined, state: Pick<GroupsState, 'muted' | 'muted_until'>, now: number): Lock {
  if (!c) return null
  if (state.muted && (state.muted_until === null || state.muted_until > now)) return { kind: 'muted', until: state.muted_until }
  return null
}

/** Сообщения только доступных чатов: подписка кончилась — «Deep» пропал из списка, и его история не видна. */
export function visibleMessages(messages: readonly DMMessage[], chats: readonly GroupChat[]): DMMessage[] {
  const open = new Set(chats.map((c) => threadOf(c.id)))
  return messages.filter((m) => open.has(m.thread_id))
}

/** Непрочитанные чата: счёт сервера или живые после «прочитано» — что больше. */
export function unreadIn(c: GroupChat, messages: readonly DMMessage[], me: string): number {
  const thread = threadOf(c.id)
  const live = messages.filter((m) => m.thread_id === thread && m.from !== me && !m.deleted && m.sent_at > c.my_read_at).length
  return Math.max(c.unread, live)
}

/** «Прочитано до»: часы ПК могут отставать от сервера — не раньше последнего сообщения ленты (как у ЛС). */
export function readAt(messages: readonly DMMessage[], thread: string, now: number): number {
  let last = 0
  for (const m of messages) if (m.thread_id === thread && m.sent_at > last) last = m.sent_at
  return Math.max(now, last)
}
