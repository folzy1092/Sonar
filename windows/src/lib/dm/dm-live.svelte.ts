import { SONAR_REQUEST_FAILED, sonarFailureKey } from '../sonar-connection'
// Настоящие личные сообщения (этап 6, docs/DM.md, API.md «Личные сообщения»): треды и ленты с сервера, отправка с
// клиентским id (повтор после обрыва не задваивает), правка, удаление, прочтение. Новые события — из живого соединения
// Rust (`live.rs` → событие `live-event`), подписка держится всё время работы Sonar (`listenGlobal` из App): входящее
// вне открытого чата — тост и счётчик `unread`. Нет соединения — опрос раз в `POLL_MS`, пока открыт экран чатов (`SocialPage`);
// тянем список тредов (с последним сообщением) и ленту только открытого треда.
// Правила черновика и правки — `dm-core.ts` (те же проверит сервер). Без сквозного шифрования — сервер видит текст.
import { socialChanged } from '../social-change'
import { chatDrafts } from './dm-drafts.svelte'
import { LiveBindings } from '../live-bindings'
import { invoke } from '@tauri-apps/api/core'
import { serverApi, nick } from '../server-api'
import { isTauri } from '../tauri'
import { account } from '../account.svelte'
import { offline } from '../offline.svelte'
import { macNotify } from '../mac-notifications'
import { toast } from '../toast.svelte'
import { errorText } from '../api'
import { t } from '../i18n.svelte'
import type { Member } from '../friends-core'
import { type DMMessage, type DMThread } from './dm-core'
import { safeThread } from '../groups/groups-core'

export const POLL_MS = 15_000

interface ServerThread {
  id: string
  room_id: string | null
  peer: Member | null
  last: DMMessage | null
  unread: number
  my_read_at: number
  peer_read_at: number
}

/** Клиентский id сообщения — тот же формат, что принимает сервер (`m_…`). */
export function clientId(): string {
  const bytes = crypto.getRandomValues(new Uint8Array(12))
  return 'm_' + [...bytes].map((b) => b.toString(36).padStart(2, '0')).join('').slice(0, 20)
}

/** Сообщение в ленту: тот же id — заменить (сервер прислал заново или правку), иначе добавить. */
export function upsert(list: readonly DMMessage[], m: DMMessage): DMMessage[] {
  const i = list.findIndex((x) => x.id === m.id)
  if (i < 0) return [...list, m]
  const next = [...list]
  next[i] = m
  return next
}

/** Новое входящее для тоста: от кого и начало текста (или что приложено). */
export function noticeText(m: DMMessage, name: string, labels: { track: string; other: string }): string {
  const text = m.text.trim() || (m.attachments[0]?.kind === 'track' ? labels.track : labels.other)
  return `${name}: ${text.length > 80 ? text.slice(0, 80) + '…' : text}`
}

class DMLive {
  threads = $state<DMThread[]>([])
  messages = $state<DMMessage[]>([])
  names = $state(new Map<string, string>())
  loaded = $state(false)
  /** Запрос списка тредов упал — экран показывает причину, если она известна, а не вечное «Загружаю…». */
  loadFailed = $state(false)
  loadIssue = $state(SONAR_REQUEST_FAILED)
  /** Открытый тред: его ленту тянем целиком, остальные — последним сообщением из списка тредов. */
  active = $state('')
  /** Непрочитанные по всем тредам (с сервера + живые) — счётчик и тосты вне экрана «Сообщество». */
  unread = $state(0)
  private perThread = new Map<string, number>()

  /** Непрочитанные одного треда (список чатов «Сообщество»); читает `unread`, чтобы обновляться вместе с ним. */
  unreadOf(id: string): number {
    void this.unread
    return this.perThread.get(id) ?? 0
  }
  private viewing = false
  private gen = 0
  private owner = ''
  private revision = 0
  private listRequest = 0

  private identity() {
    return JSON.stringify([account.server, account.sessionGeneration, account.user?.id, this.me])
  }

  private readonly removed = new Map<string, number>()

  private capture(id?: string) {
    const version = () => id ? this.removed.get(id) : this.revision
    const revision = version()
    const owner = this.identity()
    return () => revision === version() && owner === this.identity() && this.usable
  }

  private discard(id: string) {
    this.removed.set(id, ++this.revision)
    this.messages = this.messages.filter(m => m.thread_id !== id)
    delete this.history[id]
    this.refreshPending.delete(id)
    this.perThread.delete(id)
    chatDrafts.forget(id)
    if (this.active === id) this.active = ''
  }

  forgetPeer(peer: string) {
    this.revision++
    for (const th of this.threads) if (th.peer === peer) this.discard(th.id)
    this.threads = this.threads.filter(th => th.peer !== peer)
    this.names = new Map(this.names)
    this.names.delete(peer)
    this.unread = [...this.perThread.values()].reduce((n, count) => n + count, 0)
    void this.load()
  }
  private history = $state<Record<string, { first: DMMessage; last: DMMessage; more: boolean; unreadBefore: boolean }>>({})
  private fetching = new Set<string>()
  private refreshPending = new Set<string>()

  hasOlder(id: string): boolean {
    return this.history[id]?.more ?? false
  }
  private readonly liveBindings = new LiveBindings()
  private timer: ReturnType<typeof setInterval> | null = null

  get usable(): boolean {
    return isTauri && account.signedIn && !offline.on
  }

  get me(): string {
    return account.user?.username ?? ''
  }

  private resetIfOtherAccount() {
    if (this.owner === this.identity()) return
    this.owner = this.identity()
    this.revision++
    this.removed.clear()
    this.threads = []
    this.messages = []
    this.history = {}
    this.names = new Map()
    this.active = ''
    this.unread = 0
    this.perThread = new Map()
    this.loaded = false
    this.loadFailed = false
  }

  /** Список тредов (с последним сообщением каждого) и лента открытого — 2 запроса, а не 1 + N. */
  async load() {
    if (!this.usable) return
    this.resetIfOtherAccount()
    const request = ++this.listRequest
    const current = this.capture()
    let issue = SONAR_REQUEST_FAILED
    const r = await serverApi<{ threads: ServerThread[] }>('GET', 'dm/threads').catch((e) => { issue = sonarFailureKey(e); return null })
    if (!current() || request !== this.listRequest) return
    if (!r) {
      this.loadIssue = issue
      this.loadFailed = true
      return
    }
    const present = new Set(r.threads.map(th => th.id))
    const removed = this.threads.filter(th => !present.has(th.id))
    if (removed.length) {
      this.revision++
      for (const th of removed) this.discard(th.id)
    }
    const names = new Map<string, string>()
    this.threads = r.threads.map((th) => {
      if (th.peer) names.set(th.peer.username, th.peer.display_name || th.peer.username)
      return { id: th.id, peer: th.peer?.username ?? null, room_id: th.room_id, my_read_at: th.my_read_at, peer_read_at: th.peer_read_at }
    })
    this.names = names
    this.perThread = new Map(r.threads.map((th) => [th.id, th.unread || 0]))
    this.unread = r.threads.reduce((n, th) => n + (th.unread || 0), 0)
    let all = this.messages
    for (const th of r.threads) if (th.last) all = upsert(all, th.last)
    this.messages = all
    // старый тред чата «Новости» (убран 2026-12-15) — на «Общий»
    this.active = safeThread(this.active)
    // групповой чат (`g:…`, COMMUNITY Э4) открыт — не сбрасываем на первый личный
    if (!this.active || (!this.active.startsWith('g:') && !this.threads.some((th) => th.id === this.active))) this.active = this.threads[0]?.id ?? ''
    if (this.active && !this.active.startsWith('g:')) await this.loadThread(this.active)
    if (request !== this.listRequest || this.owner !== this.identity()) return
    this.loaded = true
    this.loadFailed = false
  }

  async loadThread(id: string, older = false) {
    if (!this.usable || !id) return
    if (this.fetching.has(id)) {
      if (!older) this.refreshPending.add(id)
      return
    }
    const previous = this.history[id]
    if (older && !previous?.more) return
    const query = older && previous ? '?' + new URLSearchParams({
      before: String(previous.first.sent_at), before_id: previous.first.id,
    }) : ''
    const current = this.capture(id)
    this.fetching.add(id)
    try {
      const page = await serverApi<{ messages: DMMessage[]; has_older?: boolean; unread_before?: boolean }>(
        'GET', `dm/threads/${encodeURIComponent(id)}/messages${query}`,
      ).catch(error => {
        if (error === 'dm:unavailable' && current()) {
          const peer = this.threads.find(th => th.id === id)?.peer
          if (peer) socialChanged(peer)
          else {
            this.discard(id)
            this.threads = this.threads.filter(th => th.id !== id)
            this.unread = [...this.perThread.values()].reduce((n, count) => n + count, 0)
          }
        }
        return null
      })
      if (!page || !current()) return
      const first = page.messages[0]
      const last = page.messages.at(-1)
      if (first && last) {
        const overlaps = !older && previous && page.messages.some((m) => m.id === previous.last.id)
        const more = page.has_older ?? page.messages.length === 50
        const unreadBefore = page.unread_before ?? more
        this.history[id] = overlaps
          ? { ...previous, last, unreadBefore: previous.unreadBefore && unreadBefore }
          : { first, last: older && previous ? previous.last : last, more, unreadBefore }
        let all = this.messages
        for (const m of page.messages) all = upsert(all, m)
        this.messages = all
      } else if (older && previous) {
        this.history[id] = { ...previous, more: false, unreadBefore: false }
      }
      if (this.viewing && this.active === id) await this.read(id)
    } finally {
      this.fetching.delete(id)
      if (this.refreshPending.delete(id) && this.viewing && this.active === id) void this.loadThread(id)
    }
  }

  /** Живые события — всегда, пока Sonar запущен и вошли (вызывает App): ЛС вне экрана «Сообщество» не теряются. */
  async listenGlobal() {
    if (!isTauri) return
    const active = await this.liveBindings.start(event => this.onLive(event), () => void this.load())
    if (!active?.()) return
    if (this.usable) void this.load()
  }

  stopGlobal() {
    this.liveBindings.stop()
    this.stop()
  }

  /** Экран «Сообщество» открыт: запасной опрос, пока нет живого соединения или список так и не загрузился. */
  async start() {
    const gen = ++this.gen
    this.viewing = true
    await this.load()
    if (gen !== this.gen) return // успели уйти со страницы, пока шла загрузка
    this.timer ??= setInterval(async () => {
      const live = await invoke<boolean>('live_connected').catch(() => false)
      if (this.viewing && (!live || !this.loaded)) void this.load()
    }, POLL_MS)
  }

  stop() {
    this.gen++
    this.viewing = false
    if (this.timer) clearInterval(this.timer)
    this.timer = null
  }

  private onLive(ev: Record<string, unknown>) {
    if (!this.usable) return
    this.resetIfOtherAccount()
    const type = ev.type
    if (type === 'social.changed' && typeof ev.peer === 'string') return socialChanged(ev.peer)
    if ((type === 'dm.message' || type === 'dm.edit' || type === 'dm.delete') && ev.message) {
      const m = ev.message as DMMessage
      const known = this.threads.some((th) => th.id === m.thread_id)
      // Не показываем текст из неизвестного или уже закрытого диалога до сверки с сервером.
      if (!known) {
        const current = this.capture()
        void this.load().then(() => {
          if (current() && type === 'dm.message' && m.from !== this.me
              && this.threads.some(th => th.id === m.thread_id && th.peer === m.from)
              && this.unreadOf(m.thread_id)) this.notify(m)
        })
        return
      }
      this.messages = upsert(this.messages, m)
      if (type === 'dm.message' && m.from !== this.me) {
        const seen = this.viewing && this.active === m.thread_id
        this.unread += 1
        this.perThread.set(m.thread_id, (this.perThread.get(m.thread_id) ?? 0) + 1)
        if (seen) void this.loadThread(m.thread_id)
        else this.notify(m)
      }
    } else if (type === 'dm.read' && typeof ev.thread_id === 'string' && ev.user !== this.me) {
      const at = Number(ev.at) || 0
      this.threads = this.threads.map((th) => (th.id === ev.thread_id ? { ...th, peer_read_at: Math.max(th.peer_read_at, at) } : th))
    }
  }

  private notify(m: DMMessage) {
    macNotify('message')
    toast.show(noticeText(m, this.names.get(m.from) ?? m.from, { track: t('Трек'), other: t('Вложение') }), 4000, null, null, m.from)
  }

  /** Личный тред с другом: есть — тот же, нет — новый. → id. `focus: false` — открытый чат не переключать
   *  (отправка трека из меню). */
  async open(username: string, { focus = true } = {}): Promise<string> {
    this.resetIfOtherAccount()
    const current = this.capture()
    const r = await serverApi<{ id: string }>('POST', 'dm/threads', { username: nick(username) })
    if (!current()) throw new Error(t('Объект больше недоступен'))
    if (focus) this.active = r.id
    await this.load()
    if (!current() || !this.threads.some(th => th.id === r.id)) throw new Error(t('Объект больше недоступен'))
    return r.id
  }

  /** → удалось ли: нет — экран возвращает текст в поле ввода. */
  async send(draft: DMMessage): Promise<boolean> {
    const current = this.capture(draft.thread_id)
    const m = { ...draft, id: draft.id.startsWith('m_') ? draft.id : clientId() }
    // в `messages` — только открытый тред: письмо в другой тред туда не кладём
    const shown = m.thread_id === this.active
    if (shown) this.messages = upsert(this.messages, m)
    try {
      const saved = await serverApi<DMMessage>('POST', `dm/threads/${encodeURIComponent(m.thread_id)}/messages`, {
        id: m.id,
        text: m.text,
        attachments: m.attachments,
        reply_to: m.reply_to,
      })
      if (!current()) return false
      if (shown && m.thread_id === this.active) this.messages = upsert(this.messages, saved)
      return true
    } catch (e) {
      if (!current()) return false
      if (shown) this.messages = this.messages.filter((x) => x.id !== m.id)
      toast.show(errorText(e))
      return false
    }
  }

  async replace(m: DMMessage) {
    const current = this.capture(m.thread_id)
    const before = this.messages.find((x) => x.id === m.id)
    this.messages = upsert(this.messages, m)
    try {
      const saved = m.deleted
        ? await serverApi<DMMessage>('DELETE', `dm/messages/${encodeURIComponent(m.id)}`)
        : await serverApi<DMMessage>('PATCH', `dm/messages/${encodeURIComponent(m.id)}`, { text: m.text })
      if (current()) this.messages = upsert(this.messages, saved)
    } catch (e) {
      if (!current()) return
      if (before) this.messages = upsert(this.messages, before)
      toast.show(errorText(e))
    }
  }

  async read(threadId: string) {
    const page = this.history[threadId]
    const thread = this.threads.find((th) => th.id === threadId)
    if (!page || page.unreadBefore || !thread || page.last.sent_at <= thread.my_read_at) return
    const owner = this.me
    const current = this.capture(threadId)
    const at = page.last.sent_at
    const result = await serverApi<{ at: number }>('POST', `dm/threads/${encodeURIComponent(threadId)}/read`, { at }).catch(() => null)
    if (!result || !current()) return
    const unread = this.messages.filter((m) => m.thread_id === threadId && m.from !== owner && !m.deleted && m.sent_at > result.at).length
    this.unread = Math.max(0, this.unread - (this.perThread.get(threadId) ?? 0) + unread)
    this.perThread.set(threadId, unread)
    this.threads = this.threads.map((th) => (th.id === threadId ? { ...th, my_read_at: Math.max(th.my_read_at, result.at) } : th))
  }
}

export const dmLive = new DMLive()
