import { SONAR_REQUEST_FAILED, sonarFailureKey } from './sonar-connection'
// Друзья на ПК (этап 4, API.md «Друзья»): список, заявки, поиск, отношение, профиль друга, «Сейчас слушают друзья».
// Ядро — `friends-core.ts`; запросы — `server-api.ts`. Без входа в аккаунт и в офлайне всё пусто, без ошибок на экране.
import { socialChanged } from './social-change'
import { serverApi, nick } from './server-api'
import { captureLibraryScope, onLibraryScopeChange } from './library-scope'
import { verifiedServerArtist, type PublicPlaylist, type PublicTrack } from './public-profile'
import { fromServerProfile, type Friend, type FriendRequest, type Member, type NowFriend, type RelationInfo } from './friends-core'
import type { TasteMatch } from './taste-match'
import type { Track } from './api'
import { offline } from './offline.svelte'
import { account } from './account.svelte'

/** Как часто обновлять полоску «Сейчас слушают друзья», пока Главная открыта. */
export const NOW_EVERY_MS = 30_000

/** Почему списка нет: офлайн, без входа, сервер не ответил. */
export type FriendsTrouble = 'offline' | 'signed_out' | 'error' | null

class Friends {
  list = $state<Friend[] | null>(null)
  trouble = $state<FriendsTrouble>(null)
  listIssue = $state(SONAR_REQUEST_FAILED)
  incoming = $state<FriendRequest[]>([])
  outgoing = $state<FriendRequest[]>([])
  now = $state<NowFriend[]>([])
  /** Часы сервера в ответе `/friends/now` и наши часы в тот момент — для досчёта позиции. */
  serverNow = $state(0)
  receivedAt = $state(0)

  private listRevision = 0
  private nowRevision = 0

  constructor() {
    onLibraryScopeChange(changed => {
      if (changed) this.reset('signed_out')
    })
  }

  /** Офлайн или выход из аккаунта: старые друзья и их треки не висят на экране. */
  reset(trouble: FriendsTrouble) {
    this.listRevision++
    this.nowRevision++
    this.serverNow = 0
    this.receivedAt = 0
    this.list = trouble === 'error' ? this.list : null
    this.incoming = []
    this.outgoing = []
    this.now = []
    this.trouble = trouble
  }

  private ready(): boolean {
    if (offline.on) {
      this.reset('offline')
      return false
    }
    if (!account.signedIn) {
      this.reset('signed_out')
      return false
    }
    return true
  }

  async refresh() {
    if (!this.ready()) return
    const current = captureLibraryScope()
    const revision = ++this.listRevision
    this.trouble = null
    let issue = ''
    const [list, req] = await Promise.all([
      serverApi<{ friends: Friend[] }>('GET', 'friends').catch((e) => { issue = sonarFailureKey(e); return null }),
      serverApi<{ incoming: FriendRequest[]; outgoing: FriendRequest[] }>('GET', 'friends/requests').catch(() => null),
    ])
    if (!current() || revision !== this.listRevision || !this.ready()) return
    this.listIssue = issue || SONAR_REQUEST_FAILED
    this.trouble = issue ? 'error' : null
    if (list) this.list = list.friends
    if (req) {
      this.incoming = req.incoming
      this.outgoing = req.outgoing
    }
  }

  async loadNow() {
    if (!this.ready()) return
    const current = captureLibraryScope()
    const revision = ++this.nowRevision
    const r = await serverApi<{ now: number; friends: NowFriend[] }>('GET', 'friends/now').catch(() => null)
    if (!current() || revision !== this.nowRevision || !this.ready() || !r) return
    this.now = r.friends
    this.serverNow = r.now
    this.receivedAt = Date.now()
  }

  search(q: string): Promise<(Member & { blocked?: boolean })[]> {
    return serverApi<{ users: Member[] }>('GET', `users/search?q=${encodeURIComponent(q)}`).then((r) => r.users)
  }

  relation(username: string): Promise<RelationInfo> {
    return serverApi<RelationInfo>('GET', `users/${nick(username)}/relation`)
  }

  async send(username: string) {
    const r = await serverApi<{ relation: string }>('POST', 'friends/requests', { username })
    await this.refresh()
    return r
  }

  async accept(id: string) {
    await serverApi('POST', `friends/requests/${encodeURIComponent(id)}/accept`)
    await this.refresh()
  }

  async decline(id: string) {
    await serverApi('POST', `friends/requests/${encodeURIComponent(id)}/decline`)
    await this.refresh()
  }

  async remove(username: string) {
    const current = captureLibraryScope()
    await serverApi('DELETE', `friends/${nick(username)}`)
    if (!current()) return
    this.reset(null)
    await Promise.all([this.refresh(), this.loadNow()])
  }

  async block(username: string) {
    const current = captureLibraryScope()
    await serverApi('POST', `users/${nick(username)}/block`)
    if (!current()) return
    socialChanged(nick(username), true)
    // Даже если обновление не ответит, не показываем старую выдачу после блокировки.
    this.reset(null)
    await Promise.all([this.refresh(), this.loadNow()])
  }

  async unblock(username: string) {
    await serverApi('DELETE', `users/${nick(username)}/block`)
  }

  async profile(username: string) {
    return fromServerProfile(await serverApi<Record<string, unknown>>('GET', `public/users/${nick(username)}`))
  }

  async preview(viewer: 'guest' | 'friend' | 'blocked') {
    const raw = await serverApi<Record<string, unknown>>('GET', `friends/preview/${viewer}`)
    if (viewer === 'blocked' && raw?.visible === false) return null
    if (viewer === 'blocked' || !raw || typeof raw.display_name !== 'string') throw new Error('preview_unavailable')
    return fromServerProfile(raw)
  }

  previewLikes(viewer: 'guest' | 'friend', after: number): Promise<{ count: number; tracks: PublicTrack[]; next: number | null }> {
    return serverApi('GET', `friends/preview/${viewer}/likes?after=${Math.max(0, Math.floor(after))}`)
  }

  /** Любимые профиля страницами («и ещё N», FIXES Э5в §1): `after` — сколько уже показано, `next` — следующий или null. */
  likes(username: string, after: number): Promise<{ count: number; tracks: PublicTrack[]; next: number | null }> {
    return serverApi('GET', `public/users/${nick(username)}/likes?after=${Math.max(0, Math.floor(after))}&limit=50`)
  }

  /** Открытый плейлист профиля с треками (`GET /public/users/{ник}/playlists/{id}`). */
  playlist(username: string, id: string): Promise<PublicPlaylist & { tracks: PublicTrack[]; truncated?: boolean }> {
    return serverApi('GET', `public/users/${nick(username)}/playlists/${encodeURIComponent(id)}`)
  }

  /** «Схожесть» с другом (только друзьям); `null` — сравнивать не с чем. */
  async taste(username: string): Promise<TasteMatch<Track> | null> {
    const result = await serverApi<TasteMatch<Track> | null>('GET', `users/${nick(username)}/taste`)
    return result && { ...result, artists: result.artists.map(verifiedServerArtist) }
  }
}

export const friends = new Friends()
