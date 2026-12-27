import { SONAR_REQUEST_FAILED, sonarFailureKey } from './sonar-connection'
// «Сообщество» (COMMUNITY Э3): слушатели и популярные плейлисты с сервера. Ответ слушателей лежит вместе со своим ключом
// (аккаунт · период · охват · сколько строк): страница рисует таблицу, только если ключ совпал с выбранным, — старые
// цифры под новым периодом не показываются. Кэш на минуту (у сервера свой — на 10), смена аккаунта всё сбрасывает.
import { untrack } from 'svelte'
import { captureLibraryScope, onLibraryScopeChange } from './library-scope'
import { serverApi } from './server-api'
import { account } from './account.svelte'
import { offline } from './offline.svelte'
import { parseListeners, parsePlaylists, type Listeners, type Period, type Scope, type SharedPlaylist } from './community'

export const FRESH_MS = 60_000

export const listenersKey = (owner: string, period: Period, scope: Scope, limit: number) => `${owner}|${period}|${scope}|${limit}`

class Community {
  /** Последняя таблица и её ключ; `failed` — запрос за этим ключом не удался. */
  listeners = $state<{ key: string; data: Listeners | null; failed: boolean; issue?: string } | null>(null)
  playlists = $state<SharedPlaylist[] | null>(null)
  private cache = new Map<string, { at: number; data: Listeners }>()
  playlistIssue = $state<string | null>(null)
  private playlistsAt = 0
  private playlistSeq = 0
  private seq = 0
  private owner = ''

  get usable() {
    return account.signedIn && !offline.on
  }

  constructor() {
    onLibraryScopeChange(() => this.clear())
  }

  /** Ник владельца без подписки эффекта на `account.user` (иначе каждый refresh аккаунта перезапускал бы загрузку). */
  private me(): string {
    return untrack(() => account.user?.username ?? '')
  }

  private resetIfOtherAccount() {
    const me = this.me()
    if (this.owner === me) return
    this.clear()
    this.owner = me
  }

  private clear() {
    this.seq++
    this.playlistSeq++
    this.playlistIssue = null
    this.cache.clear()
    this.listeners = null
    this.playlists = null
    this.playlistsAt = 0
  }

  /** Таблица для ключа: из кэша сразу, иначе с сервера; ответ на устаревший запрос (переключили ещё раз) не рисуем. */
  async loadListeners(period: Period, scope: Scope, limit: number) {
    if (!this.usable) return
    this.resetIfOtherAccount()
    const owner = this.owner
    const key = listenersKey(owner, period, scope, limit)
    const n = ++this.seq // до кэша: иначе поздний ответ прошлого запроса перетёр бы взятое из кэша
    const hit = this.cache.get(key)
    if (hit && Date.now() - hit.at < FRESH_MS) {
      this.listeners = { key, data: hit.data, failed: false }
      return
    }
    this.listeners = null
    const current = captureLibraryScope()
    let issue = SONAR_REQUEST_FAILED
    const raw = await serverApi<unknown>('GET', `community/listeners?period=${period}&scope=${scope}&limit=${limit}`).catch((e) => { issue = sonarFailureKey(e); return null })
    if (n !== this.seq || !current() || !this.usable || owner !== this.me()) return
    const data = parseListeners(raw)
    if (data) this.cache.set(key, { at: Date.now(), data })
    this.listeners = data ? { key, data, failed: false } : { key, data: null, failed: true, issue }
  }

  async loadPlaylists() {
    if (!this.usable) return
    this.resetIfOtherAccount()
    if (this.playlists && Date.now() - this.playlistsAt < FRESH_MS) return
    const owner = this.owner, current = captureLibraryScope(), seq = ++this.playlistSeq
    this.playlists = null
    this.playlistIssue = null
    let issue = SONAR_REQUEST_FAILED
    const raw = await serverApi<{items?: unknown}>('GET', 'community/playlists?period=week&limit=12').catch(e => {
      issue = sonarFailureKey(e)
      return null
    })
    if (!current() || !this.usable || seq !== this.playlistSeq || owner !== this.me()) return
    if (!Array.isArray(raw?.items)) {
      this.playlistIssue = issue
      return
    }
    this.playlists = parsePlaylists(raw)
    this.playlistsAt = Date.now()
  }

  /** Ключ того, что выбрано на странице, — сверять с `listeners.key`. */
  keyFor(period: Period, scope: Scope, limit: number): string {
    return listenersKey(this.me(), period, scope, limit)
  }

  /** «Сохранить к себе» на `/p/<код>` — счётчик сохранений на сервере (свой снимок сервер не считает). */
  markSaved(code: string) {
    if (!this.usable) return
    void serverApi('POST', `share/p/${encodeURIComponent(code)}/saved`).catch(() => {})
  }
}

export const community = new Community()
