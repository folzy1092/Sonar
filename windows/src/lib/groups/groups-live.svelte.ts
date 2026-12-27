// Групповые чаты с сервера (COMMUNITY Э4): список (`GET /groups`), лента открытого чата, отправка с клиентским id,
// правка, удаление, прочтение; живые `group.*` — из того же `live-event`, что ЛС (подписка — всё время работы Sonar,
// `listenGlobal` из App). Сообщения — в виде ЛС (`groups-core.ts`), чтобы их показывал тот же `ChatView`.
import { LiveBindings } from '../live-bindings'
import { serverApi } from '../server-api'
import { isTauri } from '../tauri'
import { account } from '../account.svelte'
import { offline } from '../offline.svelte'
import { toast } from '../toast.svelte'
import { errorText } from '../api'
import { clientId, upsert } from '../dm/dm-live.svelte'
import type { DMMessage } from '../dm/dm-core'
import { chatOf, isGroupId, parseGroupMessage, parseGroups, readAt, threadOf, unreadIn, visibleMessages, type GroupAuthor, type GroupChat, type GroupId, type GroupsState } from './groups-core'

class Groups {
  state = $state<GroupsState | null>(null)
  messages = $state<DMMessage[]>([])
  /** Ник → имя и аватар авторов (лента подписывает сообщения именами). */
  authors = $state(new Map<string, GroupAuthor>())
  private owner = ''
  private readonly liveBindings = new LiveBindings()

  get usable() {
    return isTauri && account.signedIn && !offline.on
  }

  get chats(): GroupChat[] {
    return this.state?.chats ?? []
  }

  private resetIfOtherAccount() {
    const me = account.user?.username ?? ''
    if (this.owner === me) return
    this.owner = me
    this.state = null
    this.messages = []
    this.authors = new Map()
  }

  private remember(a: GroupAuthor | null) {
    if (!a || this.authors.get(a.username)?.display_name === a.display_name) return
    const next = new Map(this.authors)
    next.set(a.username, a)
    this.authors = next
  }

  async load() {
    if (!this.usable) return
    this.resetIfOtherAccount()
    const owner = this.owner
    const raw = await serverApi<unknown>('GET', 'groups').catch(() => null)
    if (owner !== (account.user?.username ?? '')) return // ответ для прошлого аккаунта
    const st = parseGroups(raw)
    if (!st) return
    this.state = st
    // авторы последних сообщений — для подписи «Имя: текст» в списке чатов
    const rawChats = (raw as { chats?: unknown[] } | null)?.chats
    for (const c of Array.isArray(rawChats) ? rawChats : []) this.remember(parseGroupMessage((c as { last?: unknown })?.last)?.author ?? null)
    // чат пропал (кончилась подписка на «Deep») — и его история тоже
    let all = visibleMessages(this.messages, st.chats)
    for (const c of st.chats) if (c.last) all = upsert(all, c.last)
    this.messages = all
  }

  async loadChat(chat: GroupId) {
    if (!this.usable) return
    const raw = await serverApi<{ messages: unknown[] }>('GET', `groups/${chat}/messages`).catch(() => null)
    // не отдали ленту (кончилась подписка — 403 deep_required) — обновить список: чат пропадёт вместе с историей
    if (!raw) return void this.load()
    let all = this.messages
    for (const m of raw.messages ?? []) {
      const p = parseGroupMessage(m)
      if (!p) continue
      this.remember(p.author)
      all = upsert(all, p.message)
    }
    this.messages = all
  }

  async listenGlobal() {
    if (!isTauri) return
    await this.liveBindings.start(event => this.onLive(event))
  }

  stopGlobal() {
    this.liveBindings.stop()
  }

  private onLive(ev: Record<string, unknown>) {
    if (!this.usable || typeof ev.type !== 'string' || !ev.type.startsWith('group.')) return
    this.resetIfOtherAccount()
    const p = parseGroupMessage(ev.message)
    if (!p) return
    // правка или удаление сообщения, которого в ленте нет, — не добавляем «Сообщение удалено» из ниоткуда
    if (ev.type !== 'group.message' && !this.messages.some((m) => m.id === p.message.id)) return
    this.remember(p.author)
    this.messages = upsert(this.messages, p.message)
  }

  /** → удалось ли: нет — экран возвращает текст в поле ввода (ошибку показывает тост). */
  async send(draft: DMMessage): Promise<boolean> {
    const chat = chatOf(draft.thread_id)
    if (!isGroupId(chat)) return false
    const session = account.sessionGeneration
    const user = account.user?.username
    const current = () => session === account.sessionGeneration && user === account.user?.username
    const m = { ...draft, id: draft.id.startsWith('m_') ? draft.id : clientId() }
    this.messages = upsert(this.messages, m)
    try {
      const saved = parseGroupMessage(
        await serverApi<unknown>('POST', `groups/${chat}/messages`, { id: m.id, text: m.text, attachments: m.attachments.filter((a) => a.kind === 'track'), reply_to: m.reply_to }),
      )
      if (!current()) return false
      if (saved) this.messages = upsert(this.messages, saved.message)
      return true
    } catch (e) {
      if (!current()) return false
      this.messages = this.messages.filter((x) => x.id !== m.id)
      // сервер отвечает по-русски (слишком часто, ссылки, мут) — тексты есть в словарях (groups.ts), errorText их переводит
      toast.show(errorText(e), 4000)
      // мут мог смениться — обновим, что можно
      void this.load()
      return false
    }
  }

  async replace(m: DMMessage) {
    const chat = chatOf(m.thread_id)
    const before = this.messages.find((x) => x.id === m.id)
    this.messages = upsert(this.messages, m)
    try {
      const path = `groups/${chat}/messages/${encodeURIComponent(m.id)}`
      const raw = m.deleted ? await serverApi<unknown>('DELETE', path) : await serverApi<unknown>('PATCH', path, { text: m.text })
      const saved = parseGroupMessage(raw)
      if (saved) this.messages = upsert(this.messages, saved.message)
    } catch (e) {
      if (before) this.messages = upsert(this.messages, before)
      toast.show(errorText(e))
    }
  }

  async read(chat: GroupId) {
    const at = readAt(this.messages, threadOf(chat), Date.now())
    const mark = (when: number) => {
      if (this.state) this.state = { ...this.state, chats: this.state.chats.map((c) => (c.id === chat ? { ...c, my_read_at: Math.max(c.my_read_at, when), unread: 0 } : c)) }
    }
    mark(at)
    const r = await serverApi<{ at?: number }>('POST', `groups/${chat}/read`, { at }).catch(() => null)
    if (typeof r?.at === 'number') mark(r.at)
  }

  /** Непрочитанные чата: с сервера плюс живые после его ответа (по `my_read_at`). */
  unreadOf(chat: GroupId, me: string): number {
    const c = this.chats.find((x) => x.id === chat)
    return c ? unreadIn(c, this.messages, me) : 0
  }
}

export const groups = new Groups()
