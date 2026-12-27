// Быстрое окно (Ctrl+K, app/QuickOpen.svelte): поле и список. Ищет действия, разделы настроек,
// свои плейлисты, Любимые и историю — сразу; треки и артистов подключённых сервисов — через 250 мс
// после ввода, по реестру lib/services.ts. Поиск нечёткий (lib/quick-core.ts): по началам слов и
// в другой раскладке (ghbdtn → привет).
import type { IconName } from '../components/icons'
import { playableEntries } from './playlist-access'
import { myQuotasOn } from './my-subscription.svelte'
import { api, errorText, looksLikeLink, type Artist, type Track } from './api'
import { listShareCode } from './list-share'
import { openImport } from './import.svelte'
import { isCollectionLink } from './import'
import { connected, serviceOf, type ServiceId } from './services'
import { settings } from './settings.svelte'
import { hotkeys, effectiveMap, comboLabel } from './hotkeys.svelte'
import { spaceAction } from './hotkeys-core'
import { library } from './library.svelte'
import { toast } from './toast.svelte'
import { account } from './account.svelte'
import { captureLibraryScope, onLibraryScopeChange } from './library-scope'
import { searchOfflineAsync } from './offline-core'
import { orderMatches, trackFields } from './search-match'
import { offline } from './offline.svelte'
import { t } from './i18n.svelte'
import { tracksText } from './format'
import { interleave, normalize, rank, searchLayouts, uniqueByRef } from './quick-core'
import { OFFLINE_OFF_TITLE, QUICK_ACTIONS, QUICK_GROUPS, QUICK_SETTINGS, WAVE_MOOD_TITLE, type QuickActionId, type QuickGroupId, type QuickHint } from './quick-catalog'
import { player } from '../player/player.svelte'
import { wave, WAVE_MODES, type WaveMode } from '../player/my-wave.svelte'
import { sleep } from '../player/sleep.svelte'
import { playStation } from '../player/autoplay.svelte'
import { router, openRef, type Page } from '../app/router.svelte'
import { search } from '../app/search.svelte'
import { settingsPanel, type SettingsTab } from '../pages/settings-section.svelte'
import { lyrics } from '../lyrics/lyrics.svelte'

export type { QuickHint } from './quick-catalog'

export interface QuickItem {
  key: string
  group: QuickGroupId
  title: string
  sub: string | null
  icon: IconName
  cover: string | null
  service: ServiceId | null
  hint: QuickHint
  action?: QuickActionId
  shortcut?: string
  keepOpen?: boolean
  request?: number
  /** `shift` — Shift+Enter: трек — в очередь, плейлист — играть. */
  run: (shift: boolean) => void | Promise<void>
}

export interface QuickSection {
  id: QuickGroupId
  title: string
  items: QuickItem[]
}

/** Задержка поиска по сервисам после ввода. */
const REMOTE_DELAY_MS = 250
/** Короче — по сервисам не ищем (слишком много шума). */
const REMOTE_MIN_CHARS = 2
const REMOTE_TRACKS_PER_SERVICE = 5
const REMOTE_ARTISTS_PER_SERVICE = 4
const MAX_TRACKS = 8
const MAX_ARTISTS = 5
/** Сколько строк в своей группе: при пустом запросе и при поиске. */
const LIMIT_IDLE = 6
const LIMIT_FOUND = 5
const HISTORY_SIZE = 30

const SLEEP_MINUTES: Partial<Record<QuickActionId, number>> = { sleep_15: 15, sleep_30: 30, sleep_60: 60 }
const THEMES: Partial<Record<QuickActionId, 'dark' | 'light' | 'system'>> = {
  theme_dark: 'dark',
  theme_light: 'light',
  theme_system: 'system',
}
const PAGES: Partial<Record<QuickActionId, Page>> = {
  go_home: 'home',
  go_library: 'library',
  go_search: 'search',
  go_player: 'player',
  go_social: 'social',
  go_community: 'community',
  go_friends: 'friends',
}

/** Перед переходом — закрыть то, что лежит поверх страниц: полноэкранный плеер (он выше панели
 *  настроек) и, если идём на страницу, саму панель. Иначе переход случится под ними и его не видно. */
function leaveOverlays(keepSettings = false) {
  lyrics.close()
  if (!keepSettings) settingsPanel.close()
}

function go(page: Page, param: string | null = null) {
  leaveOverlays()
  router.go(page, param)
}

function openSettings(tab?: SettingsTab, sub?: string) {
  leaveOverlays(true)
  settingsPanel.show(tab, sub)
}

function runAction(id: QuickActionId, title: string) {
  const minutes = SLEEP_MINUTES[id]
  const theme = THEMES[id]
  const page = PAGES[id]
  if (minutes) {
    sleep.start(minutes)
    toast.show(t(title))
  } else if (theme) {
    settings.set('appearance.mode', theme)
  } else if (id === 'queue' || id === 'lyrics' || id === 'mute' || id === 'repeat') {
    if (id === 'queue' || id === 'lyrics') leaveOverlays()
    hotkeys.run(id)
  } else if (page) {
    go(page)
  } else if (id === 'toggle') {
    if (player.current) void player.command('toggle')
    else wave.toggle()
  } else if (id === 'next') return player.command('next')
  else if (id === 'prev') return player.command('prev')
  else if (id === 'like') {
    if (!player.current) toast.show(t('Ничего не играет'))
    else return library.toggleLike(player.current)
  } else if (id === 'shuffle') player.toggleShuffle()
  else if (id === 'wave') wave.toggle()
  else if (id === 'sleep_track') {
    sleep.startEndOfTrack()
    toast.show(t(title))
  } else if (id === 'sleep_off') {
    sleep.cancel()
    toast.show(t('Таймер сна выключен'))
  } else if (id === 'settings') openSettings()
  else if (id === 'offline') offline.set(!offline.on)
}

/** Название описывает действие именно в этом состоянии. Изначальное название остаётся в поиске. */
function actionLabel(a: (typeof QUICK_ACTIONS)[number]) {
  if (a.id === 'offline' && offline.on) return OFFLINE_OFF_TITLE
  if (a.id === 'toggle' && player.current) return player.playing ? 'Пауза' : 'Играть'
  if (a.id === 'like' && player.current) return library.isLiked(player.current.ref) ? 'Убрать из Любимых' : 'В Любимые'
  return a.title
}

function actionItems(): { item: QuickItem; texts: string[] }[] {
  const map = effectiveMap()
  const current = player.current
  const actions = QUICK_ACTIONS.map(a => {
    const title = t(actionLabel(a))
    const command = a.id === 'go_search' ? 'search' : a.id
    const combo = map[command] || (spaceAction(map) === command ? 'Space' : '')
    const track = ['toggle', 'like', 'lyrics', 'repeat', 'sleep_track'].includes(a.id)
    const item: QuickItem = {
      key: `action:${a.id}`,
      group: 'actions',
      action: a.id,
      shortcut: comboLabel(combo).join('+'),
      title,
      sub: track && current ? [current.title, current.artist].filter(Boolean).join(' · ') : null,
      icon: a.id === 'toggle' && !player.playing ? 'play' : a.icon,
      cover: null,
      service: null,
      hint: 'run',
      run: () => runAction(a.id, a.title),
    }
    return { item, texts: [title, t(a.title), a.title, ...a.keywords] }
  })
  const moods = WAVE_MODES.map((m) => {
    const title = t(WAVE_MOOD_TITLE, { mode: t(m.title) })
    return {
      item: {
        key: `mood:${m.id}`,
        group: 'actions' as const,
        title,
        sub: t(m.sub),
        icon: m.icon as IconName,
        cover: null,
        service: null,
        hint: 'run' as const,
        run: () => wave.setMode(m.id as WaveMode, true),
      },
      texts: [title, `${m.title.split('::').pop()} микс`, `${t(m.title)} ${t('Sonar Mix')}`, t(m.sub), m.sub, 'mood wave настроение'],
    }
  })
  return [...actions, ...moods]
}

function settingItems(): { item: QuickItem; texts: string[] }[] {
  return QUICK_SETTINGS.map((s) => {
    const path = s.path.map((p) => t(p))
    return {
      item: {
        key: `setting:${s.key}`,
        group: 'settings' as const,
        title: t(s.title),
        sub: path.length ? path.join(' · ') : null,
        icon: s.icon,
        cover: null,
        service: null,
        hint: 'open' as const,
        run: () => openSettings(s.tab, s.sub),
      },
      texts: [[t(s.title), ...path].join(' '), [s.title, ...s.path].join(' ')],
    }
  })
}

async function playOwn(id: string, title: string) {
  const current = captureLibraryScope()
  if (id === 'favorites') {
    const tracks = offline.only(await api.favorites())
    if (!current()) return
    if (tracks.length) await player.playList(tracks, 0, 'favorites', t('Любимые'))
    else toast.show(offline.on ? t('Офлайн: здесь ничего нет') : t('В Любимых пока пусто'))
    return
  }
  const pl = await api.playlist(id)
  if (!current() || pl.id !== id) return
  const entries = offline.only(playableEntries(pl, myQuotasOn()))
  if (entries.length) await player.playList(entries, 0, `playlist:${id}`, title)
  else if (offline.on && !offline.only(pl.tracks ?? []).length) toast.show(t('Офлайн: здесь ничего нет'))
  else toast.show(pl.tracks?.length ? t('За лимитом этого плейлиста') : t('В плейлисте нет треков'))
}

function libraryItems(): { item: QuickItem; texts: string[] }[] {
  const own = (id: string, title: string, sub: string | null, cover: string | null, icon: IconName, extra: string[]) => ({
    item: {
      key: `pl:${id}`,
      group: 'library' as const,
      title,
      sub,
      icon,
      cover,
      service: null,
      hint: 'open-play' as const,
      run: (shift: boolean) => (shift ? playOwn(id, title) : go('playlist', id)),
    },
    texts: [title, ...extra],
  })
  return [
    own('favorites', t('Любимые'), t('Медиатека'), null, 'heart', ['Любимые', 'favorites', 'likes', 'лайки']),
    ...library.playlists
      .filter((p) => !p.hidden)
      .map((p) => own(p.id, p.name, tracksText(p.track_count), p.covers[0] ?? null, 'playlist', [])),
  ]
}

/** Трек из поиска — как на странице поиска (с «Авто похожими» следом похожие), из истории — как
 *  в списке истории (контекст `recent`, очередь «История»). */
function playTrack(group: 'history' | 'tracks', list: Track[], i: number) {
  const context = group === 'history' ? 'recent' : 'search'
  if (settings.get('general.similar_autoplay')) return playStation(list[i], context)
  return player.playList(list, i, context, group === 'history' ? t('История') : null)
}

function trackItem(group: 'history' | 'tracks', list: Track[], i: number): QuickItem {
  const tr = list[i]
  return {
    key: `${group}:${tr.ref}`,
    group,
    title: tr.title,
    sub: tr.artist,
    icon: 'music',
    cover: tr.cover_url,
    service: serviceOf(tr.ref),
    hint: 'play',
    run: async (shift) => {
      if (!shift) return playTrack(group, list, i)
      await player.addToQueue([tr], false)
      toast.show(t('В очереди: {title}', { title: tr.title }))
    },
  }
}

function artistItem(a: Artist): QuickItem {
  return {
    key: `artist:${a.ref}`,
    group: 'artists',
    title: a.name,
    sub: t('Артист'),
    icon: 'user',
    cover: a.avatar_url,
    service: serviceOf(a.ref),
    hint: 'open',
    run: () => {
      leaveOverlays()
      openRef(a.ref)
    },
  }
}

/** Вставили ссылку (владелец 2026-12-07: ссылка SoundCloud в Ctrl+K искалась как текст): ссылка сервиса или
 *  код ссылки Sonar — то же, что «Перенести по ссылке» в Медиатеке (`Library.svelte` `openLink`). */
function linkOf(query: string): string | null {
  const q = query.trim()
  return q && (looksLikeLink(q) || listShareCode(q) !== null) ? q : null
}

function linkItem(link: string): QuickItem {
  let sub = link
  try {
    const u = new URL(link)
    sub = u.host.replace(/^www\./, '') + u.pathname
  } catch {
    // `spotify:…` и коды Sonar — как есть
  }
  return {
    key: 'link',
    group: 'actions',
    title: t('Открыть ссылку'),
    sub,
    icon: 'link',
    cover: null,
    service: null,
    hint: 'open',
    run: () => {
      if (offline.on) return
      leaveOverlays()
      const code = listShareCode(link)
      if (code) router.go('shared', code)
      else if (isCollectionLink(link)) openImport(link)
      else {
        // трек, артист и прочее — в Поиск: там карточка ссылки (`SearchLink`)
        search.query = link
        router.go('search')
      }
    },
  }
}

class Quick {
  open = $state(false)
  query = $state('')
  /** Растёт с каждым открытием — ключ каскада списка. */
  opened = $state(0)
  history = $state<Track[]>([])
  tracks = $state<Track[]>([])
  artists = $state<Artist[]>([])
  searching = $state(false)
  remoteError = $state<string | null>(null)

  favorites = $derived.by(() => {
    const ids = settings.get('hotkeys.favorites')
    return new Set(QUICK_ACTIONS.filter(a => Array.isArray(ids) && ids.includes(a.id)).map(a => a.id))
  })

  toggleFavorite(id: QuickActionId) {
    const next = new Set(this.favorites)
    if (next.has(id)) next.delete(id)
    else next.add(id)
    settings.set('hotkeys.favorites', [...next])
  }

  private local = $state(false)
  private seq = $state(0)
  private timer: ReturnType<typeof setTimeout> | null = null

  constructor() {
    onLibraryScopeChange(() => {
      this.hide()
      this.query = ''
      this.history = []
    })
    offline.onChange(on => {
      if (on && this.open) this.setQuery(this.query)
    })
  }

  /** Группы с результатами — по порядку QUICK_GROUPS, пустые не показываются. */
  sections = $derived.by(() => {
    // Одинаковые ключи строк при новом запросе не означают то же действие.
    const request = this.seq
    return this.build(this.query).map(section => ({
      ...section, items: section.items.map(item => ({ ...item, request })),
    }))
  })

  show() {
    if (this.open) return
    this.query = ''
    this.resetRemote()
    this.opened++
    this.open = true
    this.history = []
    if (!offline.on) {
      void library.load()
      void this.loadHistory()
    }
  }

  hide() {
    if (!this.open) return
    this.open = false
    this.local = false
    this.history = []
    this.resetRemote()
  }

  toggle() {
    if (this.open) this.hide()
    else this.show()
  }

  setQuery(q: string) {
    const same = this.query.trim() === q.trim()
    this.local = !!q.trim() && (offline.on || (same && this.local))
    this.query = q
    // ссылку текстом по сервисам не ищем — для неё одна строка «Открыть ссылку» (`build`)
    if (linkOf(q)) this.resetRemote()
    else this.scheduleRemote(q)
  }

  /** Выполнить строку и закрыть окно. Ошибка — тостом. */
  run(item: QuickItem, shift: boolean) {
    if (!this.open || item.request !== this.seq) return
    const latest = this.sections.flatMap(group => group.items).find(row => row.key === item.key)
    if (!latest) return
    const opening = this.opened
    const owner = captureLibraryScope()
    const current = () => owner() && opening === this.opened
    if (!latest.keepOpen) this.hide()
    Promise.resolve()
      .then(() => { if (current()) return latest.run(shift) })
      .catch((e) => { if (current()) toast.show(errorText(e)) })
  }

  private async loadHistory() {
    const session = account.sessionGeneration, opened = this.opened
    const rows = await api.recentTracks(HISTORY_SIZE).catch(() => [])
    if (this.open && opened === this.opened && session === account.sessionGeneration && !offline.on) this.history = rows
  }

  private resetRemote() {
    if (this.timer) clearTimeout(this.timer)
    this.timer = null
    this.seq++
    this.tracks = []
    this.artists = []
    this.searching = false
    this.remoteError = null
  }

  private scheduleRemote(q: string) {
    this.resetRemote()
    const query = normalize(q)
    if (!query || (!this.local && query.length < REMOTE_MIN_CHARS)) return
    const my = this.seq
    this.searching = true
    // Выход из офлайна во время задержки ввода не меняет адресата запроса.
    const local = this.local, session = account.sessionGeneration
    this.timer = setTimeout(() => void this.searchRemote(query, my, local, session), REMOTE_DELAY_MS)
  }

  private async searchRemote(q: string, my: number, local: boolean, session: number) {
    const owns = () => my === this.seq && session === account.sessionGeneration
    const current = () => owns() && !offline.on
    if (!owns()) {
      if (my === this.seq) this.searching = false
      return
    }
    try {
      if (local || offline.on) {
        const rows = await offline.pool({ variants: true })
        const hits = await searchOfflineAsync(rows, q, MAX_TRACKS, owns)
        if (hits && owns()) this.tracks = hits
        return
      }
      const services = connected(await api.servicesList()).filter((s) => s.caps.search)
      if (!current()) return
      // ничего — возможно, набрано не в той раскладке: пробуем каждую (en → ru, en → uk, кириллица → en)
      const ids = services.map((s) => s.id)
      const found = await searchLayouts(
        q,
        (variant) => this.fetchFrom(ids, variant),
        (r) => !r.failed && !r.tracks.length && !r.artists.length,
        () => current(),
      )
      if (!current()) return
      this.tracks = found.tracks
      this.artists = found.artists
      this.remoteError = found.failed ? t('Сервисы не ответили — попробуй ещё раз') : null
    } catch (e) {
      if (current()) this.remoteError = errorText(e)
    } finally {
      if (my === this.seq) this.searching = false
    }
  }

  /** Треки и артисты со всех сервисов сразу. `failed` — не ответил ни один. */
  private async fetchFrom(ids: ServiceId[], q: string) {
    if (!ids.length) return { tracks: [], artists: [], failed: false }
    const [tracks, more] = await Promise.all([
      Promise.allSettled(ids.map((id) => api.search(q, id, REMOTE_TRACKS_PER_SERVICE, settings.verifiedProfileStamp()))),
      Promise.allSettled(ids.map((id) => api.searchMore(q, id, REMOTE_ARTISTS_PER_SERVICE))),
    ])
    const ok = <T>(r: PromiseSettledResult<T>[]) => r.flatMap((x) => (x.status === 'fulfilled' ? [x.value] : []))
    return {
      tracks: uniqueByRef(orderMatches(interleave(ok(tracks)), q, trackFields)).slice(0, MAX_TRACKS),
      artists: uniqueByRef(orderMatches(interleave(ok(more).map(m => m.artists)), q, a => [a.name])).slice(0, MAX_ARTISTS),
      failed: [...tracks, ...more].every((r) => r.status === 'rejected'),
    }
  }

  private build(query: string): QuickSection[] {
    const link = linkOf(query)
    if (link) return offline.on ? [] : [{ id: 'actions', title: t('Действия'), items: [linkItem(link)] }]
    const q = normalize(query)
    const pick = (rows: { item: QuickItem; texts: string[] }[], limit: number, music = false) => {
      // Команды и сочетания не угадываем по опечаткам. В музыке сохраняем поиск по инициалам.
      const ordinary = rank(rows, q, r => r.texts, limit)
      if (!q || !music) return ordinary.map(r => r.item)
      const matched = orderMatches(rows, q, r => r.texts, true)
      return [...new Set([...matched, ...ordinary])].slice(0, limit).map(r => r.item)
    }
    const limit = q ? LIMIT_FOUND : LIMIT_IDLE
    const history = offline.only(this.history)
    const historyRows = history.map((tr, i) => ({ ref: tr.ref, item: trackItem('history', history, i), texts: [tr.title, tr.artist, `${tr.title} ${tr.artist}`] }))
    const tracks = this.tracks
    const actions = actionItems()
    const byId = new Map(actions.map(({ item }) => [item.action, item]))
    const idle: QuickActionId[] = player.current
      ? ['toggle', 'like', 'queue', 'next', 'prev', 'lyrics', 'shuffle', 'wave', 'mute', 'repeat', 'settings', 'go_library']
      : ['go_search', 'go_library', 'wave', 'go_home', 'settings', 'offline', 'go_friends']
    const items: Record<QuickGroupId, QuickItem[]> = {
      favorites: q ? [] : [...this.favorites].map(id => ({ ...byId.get(id)!, group: 'favorites' })),
      actions: q ? pick(actions, limit) : idle.filter(id => !this.favorites.has(id)
        && PAGES[id] !== router.page && (id !== 'lyrics' || lyrics.hasText)).slice(0, limit).map(id => byId.get(id)!),
      settings: q ? pick(settingItems(), limit) : [],
      library: pick(libraryItems(), limit, true),
      history: pick(uniqueByRef(q ? orderMatches(historyRows, q, r => r.texts) : historyRows), limit, true),
      tracks: tracks.map((_, i) => trackItem('tracks', tracks, i)),
      artists: this.artists.map(artistItem),
    }
    if (this.local && !offline.on && q.length >= REMOTE_MIN_CHARS) {
      // Оставляем Enter на первом локальном результате. Если ничего нет,
      // Enter сразу запускает ручной поиск по подключённым сервисам.
      const group = QUICK_GROUPS.findLast(g => items[g.id].length)?.id ?? 'actions'
      const request = this.seq
      items[group].push({
        key: 'search-online', group, title: t('Найти в сервисах'), sub: query, icon: 'search',
        cover: null, service: null, hint: 'run', keepOpen: true,
        run: () => {
          if (!this.open || !this.local || offline.on || request !== this.seq) return
          this.local = false
          this.scheduleRemote(query)
        },
      })
    }
    const first = QUICK_GROUPS.flatMap(g => items[g.id])[0]
    const playsOnEnter = first && (first.hint === 'play' || first.key.startsWith('mood:') ||
      ['action:toggle', 'action:next', 'action:prev', 'action:wave'].includes(first.key))
    const localOnly = this.local
    if (q && (!localOnly || playsOnEnter)) {
      const result: QuickItem = {
        key: 'all-results', group: 'actions', title: t('Все результаты по «{query}»', { query: query.trim() }),
        sub: null, icon: 'search', cover: null, service: null, hint: 'open',
        run: () => {
          leaveOverlays()
          search.artistQuery = null
          search.tab = 'Все'
          search.source = 'all'
          search.restoreText(query.trim(), localOnly)
          router.go('search')
          search.focusRequest++
        },
      }
      // A typed query never plays merely because a provider or recent track
      // happened to rank first. Choosing the labelled action still plays.
      if (playsOnEnter) items.actions.unshift(result)
      else items.actions.push(result)
    }
    return QUICK_GROUPS.map((g) => ({ id: g.id, title: t(g.title), items: items[g.id] })).filter((s) => s.items.length)
  }
}

export const quick = new Quick()
