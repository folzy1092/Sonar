// Входящие от друзей (docs/PACK_2.md §12–§13, API.md «Реакции и предложения»): реакции на «сейчас играет» и
// «Предложить в очередь». Живые события — `live-event` с типом `inbox.item` (live.rs), подписка всё время работы Sonar
// (`listenGlobal` из App); без живого соединения — опрос `GET /inbox?since=` раз в `POLL_MS`. Правила — `inbox-core.ts`.
import { LiveBindings } from './live-bindings'
import { serverApi } from './server-api'
import { isTauri } from './tauri'
import { account } from './account.svelte'
import { offline } from './offline.svelte'
import { settings } from './settings.svelte'
import { macNotify } from './mac-notifications'
import { toast } from './toast.svelte'
import { errorText, type Track } from './api'
import { t } from './i18n.svelte'
import { player } from '../player/player.svelte'
import { inboxTrack } from './catalog-track'
import { removedTracks } from './removed-tracks.svelte'
import { canReact, mergeItems, newReactions, pending, trackCard, type InboxAnswer, type InboxItem } from './inbox-core'

export const POLL_MS = 60_000
const TOAST_MS = 4000

/** Тост о реакции: «Костя 🔥 «Трек»». */
export function reactionText(i: InboxItem): string {
  const name = i.from.display_name || i.from.username
  return `${name} ${i.emoji ?? ''} «${i.track?.title ?? ''}»`
}

class Inbox {
  private stored = $state<InboxItem[]>([])
  private scope() { return JSON.stringify([account.server, account.user?.id, account.sessionGeneration]) }
  get items() { return this.owner === this.scope() ? this.stored : [] }
  set items(rows: InboxItem[]) { this.owner = this.scope(); this.stored = rows }
  /** Когда я последний раз реагировал другу (ник → мс): гасим кнопки на 30 с, как сервер. */
  sent = $state(new Map<string, number>())
  /** Тикает раз в секунду, пока есть погашенные кнопки — `canReactTo` пересчитается сам. */
  clock = $state(Date.now())
  private owner = $state('')
  private readonly liveBindings = new LiveBindings()
  private timer: ReturnType<typeof setInterval> | null = null
  private ticker: ReturnType<typeof setInterval> | null = null
  private loading?: object
  private pageAfter: InboxItem | undefined
  /** Первая загрузка прошла: дальше новые реакции из опроса — тостом (до неё — старьё за неделю). */
  private primed = false
  /** Предложения, на которые ответ уже ушёл: второй клик не ставит трек в очередь ещё раз. */
  answering = $state(new Set<string>())

  get usable(): boolean {
    return isTauri && account.signedIn && !offline.on
  }

  /** Предложения без ответа — карточки по одной, старые первыми. */
  get waiting(): InboxItem[] {
    return pending(this.items, this.clock)
  }

  private resetIfOtherAccount() {
    const me = this.scope()
    if (this.owner === me) return
    this.owner = me
    this.items = []
    this.sent = new Map()
    this.primed = false
    this.pageAfter = undefined
    this.answering = new Set()
  }

  forgetPeer(peer: string) {
    this.loading = undefined
    this.items = this.items.filter(i => i.from.username !== peer)
    void this.load()
  }

  private reconnect() {
    // За время разрыва закрытая связь могла исчезнуть из выдачи без новой строки курсора.
    this.loading = undefined
    this.pageAfter = undefined
    this.primed = false
    this.items = []
    void this.load()
  }

  async load() {
    if (!this.usable || this.loading) return
    this.resetIfOtherAccount()
    const request = {}
    this.loading = request
    try {
      const owner = this.owner
      while (true) {
        const query = new URLSearchParams({ since: String(this.pageAfter?.updated_at ?? 0) })
        if (this.pageAfter) query.set('since_id', this.pageAfter.id)
        const r = await serverApi<{ items: InboxItem[] }>('GET', 'inbox?' + query).catch(() => null)
        if (request !== this.loading || !r || !this.usable || this.owner !== owner || this.scope() !== owner) return
        const after = r.items.at(-1)
        if (after) this.pageAfter = after
        const fresh = newReactions(this.items, r.items)
        this.items = mergeItems(this.items, r.items)
        const last = fresh.at(-1)
        if (this.primed && last) this.toastReaction(last)
        if (r.items.length < 200) break
      }
      this.primed = true
    } finally {
      if (request === this.loading) this.loading = undefined
    }
  }

  /** Живые события и запасной опрос — на всё время работы Sonar (вызывает App). */
  async listenGlobal() {
    if (!isTauri) return
    const active = await this.liveBindings.start(event => this.onLive(event), () => this.reconnect())
    if (!active?.()) return
    this.timer = setInterval(() => void this.load(), POLL_MS)
    void this.load()
  }

  stopGlobal() {
    this.liveBindings.stop()
    this.loading = undefined
    if (this.timer) clearInterval(this.timer)
    if (this.ticker) clearInterval(this.ticker)
    this.timer = this.ticker = null
    this.sent = new Map()
  }

  private onLive(ev: Record<string, unknown>) {
    if (!this.usable || ev.type !== 'inbox.item' || !ev.item || typeof ev.item !== 'object') return
    this.resetIfOtherAccount()
    const item = ev.item as InboxItem
    const known = this.items.some((i) => i.id === item.id)
    this.items = mergeItems(this.items, [item])
    if (!known && !item.read_at && item.kind === 'reaction') this.toastReaction(item)
  }

  private toastReaction(item: InboxItem) {
    if (!settings.get('notify.reactions')) return
    macNotify('reaction')
    toast.show(reactionText(item), TOAST_MS, null, null, item.from.username)
  }

  async markRead(item: InboxItem) {
    if (!this.usable || item.read_at || !this.items.some(i => i.id === item.id)) return
    const session = account.sessionGeneration
    const saved = await serverApi<InboxItem>('POST', 'inbox/' + encodeURIComponent(item.id) + '/read', {})
    if (session === account.sessionGeneration && saved.id === item.id && this.owner === this.scope() && this.items.some(i => i.id === item.id)) {
      this.items = mergeItems(this.items, [saved])
    }
  }

  canReactTo(username: string): boolean {
    return canReact(this.sent.get(username), this.clock)
  }

  private markSent(username: string) {
    const now = Date.now()
    this.sent = new Map(this.sent).set(username, now)
    this.clock = now
    this.ticker ??= setInterval(() => {
      this.clock = Date.now()
      if ([...this.sent.values()].every((at) => canReact(at, this.clock)) && this.ticker) {
        clearInterval(this.ticker)
        this.ticker = null
      }
    }, 1000)
  }

  async react(username: string, track: Pick<Track, 'ref' | 'title' | 'artist' | 'cover_url' | 'duration_ms'>, emoji: string) {
    if (!this.usable || !this.canReactTo(username)) return
    this.markSent(username)
    try {
      await serverApi('POST', 'reactions', { to: username, ref: track.ref, emoji, track: trackCard(track) })
    } catch (e) {
      toast.show(errorText(e))
    }
  }

  async suggest(username: string, name: string, track: Track) {
    if (!this.usable) return
    try {
      await serverApi('POST', 'suggestions', { to: username, track: { ...trackCard(track), kind: 'track' } })
      toast.show(t('Предложили {name}: «{title}»', { name, title: track.title }))
    } catch (e) {
      toast.show(errorText(e))
    }
  }

  /** Сначала ответ серверу (карточка гаснет на всех моих устройствах), потом — в очередь. Уже отвечено (здесь или с
   *  другого устройства) — в очередь не ставим; ошибка (например, 409 «уже ответили») — список подтягиваем заново. */
  async answer(item: InboxItem, action: InboxAnswer) {
    if (!item.track || item.kind !== 'suggestion' || item.answer || this.answering.has(item.id)) return
    const ref = item.track.ref
    const owner = this.scope()
    const active = () => owner === this.scope() && account.signedIn && !offline.on
    const pendingHere = () => active() && this.items.some(i => i.id === item.id && !i.answer && i.track?.ref === ref)
    if (!pendingHere()) return
    this.answering = new Set(this.answering).add(item.id)
    try {
      // До отправки согласия проверяем именно этот ref, в том числе после возврата из уведомлений.
      const track = action === 'no' ? undefined : await inboxTrack(ref)
      if (!pendingHere()) return
      if (!track && action !== 'no') return toast.show(t('Объект больше недоступен'))
      const { repeat, ...saved } = await serverApi<InboxItem>('POST', `suggestions/${encodeURIComponent(item.id)}/answer`, { action })
      if (!active() || !this.items.some(i => i.id === item.id) || saved.id !== item.id || saved.kind !== 'suggestion') return
      this.items = mergeItems(this.items, [saved])
      if (track && !repeat && saved.answer === action && saved.track?.ref === ref && !removedTracks.refs.has(ref)) {
        await player.addToQueue([track], action === 'next')
      }
    } catch (e) {
      if (!active()) return
      toast.show(errorText(e))
      void this.load()
    } finally {
      if (owner === this.owner) {
        const next = new Set(this.answering)
        next.delete(item.id)
        this.answering = next
      }
    }
  }
}

export const inbox = new Inbox()
