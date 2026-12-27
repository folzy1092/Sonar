// Простой роутер страниц: текущая страница с параметром + история для кнопки «назад».
// playlist: 'favorites' | 'pl_…' (свой) | 'sm_…' (умный, SmartPlaylistPage) | 'scpl:…' / 'ympl:…' (плейлист сервиса);
// artist: 'sca:…' / 'yma:…'; album: 'scalb:…' / 'ymalb:…' (префиксы — lib/services).
import { searchRoute } from './search-route'
import { untrack } from 'svelte'
import type { SearchSnapshot } from './search.svelte'
import { onImportScopeChange } from '../lib/import-scope'
import { action } from '../lib/actions'
import { refKind } from '../lib/services'
// profile — предпросмотр своего публичного профиля («Как видят мой профиль»);
// import — перенос плейлиста по ссылке с подбором пар (параметр — ссылка или ref, lib/import.svelte).
// dupes — «Найти дубли» в 'favorites' | 'pl_…' (pages/DupesPage.svelte).
// mix — подборка «Для тебя» с Главной: 'daypart' | 'recent' | 'new' | 'fresh' | 'like' (pages/MixPage.svelte).
// social — «Сообщество»: комнаты и сообщения, пока комнат нет — демо (pages/SocialPage.svelte), параметр 'chat' — сразу чат.
// friends — «Друзья» (pages/FriendsPage.svelte); user — профиль другого слушателя, параметр — @ник (pages/UserPage.svelte).
// friend-likes — открытый список «Любимые» в чужом профиле, параметр — @ник.
// shared — плейлист или альбом по ссылке `/p/<код>` / `sonar://playlist/<код>`, параметр — код (pages/SharedListPage.svelte).
export type Page =
  | 'home'
  | 'player'
  | 'search'
  | 'library'
  | 'playlist'
  | 'artist'
  | 'album'
  | 'profile'
  | 'import'
  | 'dupes'
  | 'mix'
  | 'social'
  | 'community'
  | 'friends'
  | 'user'
  | 'friend-likes'
  | 'shared'

interface Route {
  page: Page
  param: string | null
  search?: SearchSnapshot
  fromChat?: { thread: string; session: number }
}

export class Router {
  private route = $state<Route>({ page: 'home', param: null })
  private stack = $state<Route[]>([])
  /** Куда вернуться кнопкой «вперёд» (боковая кнопка мыши) после «назад». */
  private ahead = $state<Route[]>([])

  get page() {
    return this.route.page
  }

  get param() {
    return this.route.param
  }

  /** Ключ для перерисовки страницы: другой плейлист — новая страница. */
  get key() {
    return `${this.route.page}:${this.route.param ?? ''}`
  }

  get canGoBack() {
    return this.stack.length > 0
  }

  get canGoForward() {
    return this.ahead.length > 0
  }

  private leaving(): Route {
    return this.page === 'search' ? { ...this.route, search:untrack(() => searchRoute.context?.snapshot()) } : this.route
  }

  private restore(route: Route) {
    if (route.page === 'search' && route.search) searchRoute.context?.restore(route.search)
    this.route = route
  }

  forgetSearches() {
    for (const entry of [...this.stack, ...this.ahead, this.route]) delete entry.search
  }

  go(page: Page, param: string | null = null) {
    if (page === this.route.page && param === this.route.param) return
    action(`open ${page}`)
    this.stack.push(this.leaving())
    if (this.stack.length > 50) this.stack.shift()
    this.ahead = []
    this.route = { page, param }
  }

  roomFromChat(thread: string, session: number) {
    this.go('social', 'room')
    this.route.fromChat = { thread, session }
  }

  /** Закрытая комната не должна ожить через «Назад» или боковую кнопку мыши. */
  finishRoom(active: string, session: number) {
    const room = (r: Route) => r.page === 'social' && r.param !== 'chat'
    this.stack = this.stack.filter(r => !room(r))
    this.ahead = this.ahead.filter(r => !room(r))
    if (!room(this.route)) return
    const origin = this.route.fromChat
    const previous = this.stack.at(-1)
    const chat = previous?.page === 'social' && previous.param === 'chat'
    if (origin && chat) this.stack.pop()
    if (origin && chat && active && origin.thread === active && origin.session === session) {
      this.route = previous
    } else {
      if (this.stack.at(-1)?.page === 'community') this.stack.pop()
      this.route = { page: 'community', param: null }
    }
  }

  /** Ссылка импорта — черновик аккаунта, включая кнопки назад / вперёд. */
  forgetImports() {
    this.stack = this.stack.filter((r) => r.page !== 'import')
    this.ahead = this.ahead.filter((r) => r.page !== 'import')
    if (this.page === 'import') this.route = { page: 'library', param: null }
  }

  back() {
    const prev = this.stack.pop()
    if (!prev) return
    this.ahead.push(this.leaving())
    action(`open ${prev.page}`)
    this.restore(prev)
  }

  forward() {
    const next = this.ahead.pop()
    if (!next) return
    this.stack.push(this.leaving())
    action(`open ${next.page}`)
    this.restore(next)
  }
}

export const router = new Router()
onImportScopeChange(() => router.forgetSearches())

/** Куда ведёт ref: исполнитель, альбом или плейлист. */
export function openRef(ref: string) {
  const kind = refKind(ref)
  if (kind === 'artist') router.go('artist', ref)
  else if (kind === 'album') router.go('album', ref)
  else router.go('playlist', ref)
}
