// Медиатека в памяти интерфейса: что лайкнуто и список плейлистов Sonar. Источник правды —
// локальная база (команды Rust); здесь — копия для сердечек и меню «Добавить в плейлист».
import { api, errorText, type Album, type Artist, type DupeListId, type Playlist, type RemovedDupes, type Track } from './api'
import { settings } from './settings.svelte'
import { receiptText } from './playlist-receipt'
import { captureLibraryScope, onLibraryScopeChange } from './library-scope'
import { additionRoom, FREE_ROWS } from './playlist-access'
import { toast } from './toast.svelte'
import { downloads } from './downloads.svelte'
import { t } from './i18n.svelte'
import { isTrackRef } from './services'
import { tracksText } from './format'
import { canCreatePlaylist, FREE_LIMITS } from './subscription'
import { myQuotasOn, mySubscription, quotaTestNote, testFreeOn } from './my-subscription.svelte'

type Likeable = Track | Album | Artist

/** Сколько висит тост «Убрано … · Отменить» после чистки дублей. */
const UNDO_MS = 8000

class Library {
  liked = $state(new Set<string>())
  playlists = $state<Playlist[]>([])
  /** Меняется после каждой правки — страницы медиатеки перезагружают данные. */
  version = $state(0)
  /** Лайки и свои плейлисты уже пришли (Медиатека вычитает перенесённые плейлисты сервисов только после этого). */
  ready = $state(false)
  private loaded = false
  private requested = false
  private read = 0
  private listRead = 0

  constructor() {
    onLibraryScopeChange(changed => {
      this.loaded = false
      if (changed) {
        this.liked = new Set()
        this.playlists = []
        this.ready = false
        this.version++
      }
      if (!this.requested) return
      // Смена входа объявляется до обновления полей аккаунта. Несколько уведомлений
      // подряд требуют одного чтения и не зависят от сети или события sync-applied.
      const current = captureLibraryScope()
      queueMicrotask(() => { if (current()) void this.load() })
    })
  }

  async load(force = false) {
    if (this.loaded && !force) return
    this.requested = true
    this.loaded = true
    const read = ++this.read, lists = ++this.listRead
    const current = captureLibraryScope()
    try {
      const [liked, playlists] = await Promise.all([api.likedRefs(), api.playlists()])
      if (!current() || read !== this.read) return
      this.liked = new Set(liked)
      if (lists === this.listRead) this.playlists = playlists
      this.ready = true
    } catch {
      if (current() && read === this.read) this.loaded = false
    }
  }

  isLiked(ref: string | null | undefined) {
    return !!ref && this.liked.has(ref)
  }

  // Только локальный режим проверки. Восстановление и синхронизацию не ограничиваем.
  private canLike(count: number) {
    if (!testFreeOn()) return true
    if (!this.ready) {
      void this.load()
      toast.show(t('Загрузка…'))
      return false
    }
    if (this.liked.size + count <= 500 || [...this.liked].filter(isTrackRef).length + count <= 500) return true
    toast.show(t('Тест Free ограничивает Любимые 500 треками. Освободи место или выключи тест.'))
    return false
  }

  async toggleLike(item: Likeable) {
    const current = captureLibraryScope()
    const on = !this.liked.has(item.ref)
    if (on && isTrackRef(item.ref) && !this.canLike(1)) return
    const next = new Set(this.liked)
    if (on) next.add(item.ref)
    else next.delete(item.ref)
    this.liked = next
    try {
      await api.setLike(item.ref, on, on ? item : undefined)
      if (!current()) return
      this.version++
      if (on) void downloads.fillLiked(item.ref)
    } catch (e) {
      if (!current()) return
      toast.show(errorText(e))
      await this.load(true)
    }
  }

  /** Лайкнуть все треки разом (меню плейлиста Sonar); вернёт, сколько добавилось в Любимые. */
  async likeAll(tracks: Track[]) {
    const current = captureLibraryScope()
    const fresh = tracks.filter((x, i) => !this.liked.has(x.ref) && tracks.findIndex((y) => y.ref === x.ref) === i)
    if (!fresh.length) return 0
    if (!this.canLike(fresh.length)) return null
    const next = new Set(this.liked)
    for (const x of fresh) next.add(x.ref)
    this.liked = next
    try {
      // с конца: в Любимых новые сверху, так верх плейлиста и окажется сверху, а его низ — снизу
      for (const x of [...fresh].reverse()) {
        await api.setLike(x.ref, true, x)
        if (!current()) return 0
      }
    } catch (e) {
      if (!current()) return 0
      toast.show(errorText(e))
      await this.load(true)
      if (!current()) return 0
    }
    this.version++
    void downloads.fillLiked()
    return fresh.length
  }

  /** Снять лайк с отмеченных треков (режим выбора в Любимых); вернёт, сколько убралось. */
  async unlikeAll(tracks: Track[]) {
    const current = captureLibraryScope()
    const refs = [...new Set(tracks.map((x) => x.ref))].filter((r) => this.liked.has(r))
    if (!refs.length) return 0
    const next = new Set(this.liked)
    for (const r of refs) next.delete(r)
    this.liked = next
    try {
      await api.syncAllowMassDelete()
      if (!current()) return 0
      for (const r of refs) {
        await api.setLike(r, false)
        if (!current()) return 0
      }
    } catch (e) {
      if (!current()) return 0
      toast.show(errorText(e))
      await this.load(true)
      if (!current()) return 0
    }
    this.version++
    return refs.length
  }

  /** Снять все лайки треков (после двойного подтверждения в меню Любимых). */
  async clearFavorites() {
    const current = captureLibraryScope()
    try {
      const n = await api.clearFavorites()
      if (!current()) return
      await this.refreshRemoved('favorites')
      if (!current()) return
      toast.show(n ? t('Любимые очищены, убрано {tracks}', { tracks: tracksText(n) }) : t('В Любимых и так пусто'))
    } catch (e) {
      if (current()) toast.show(errorText(e))
    }
  }

  /** Only a native receipt changes the visible copy. Never replace independent mutations
   *  with the playlist array captured when an IPC request started. */
  applyPlaylistReceipt(result: Playlist | { removed: string }, accept: () => boolean) {
    if (!accept()) return
    ++this.listRead // invalidate a load/refresh which started before this commit
    if ('removed' in result) this.playlists = this.playlists.filter(p => p.id !== result.removed)
    else {
      const row = result.tracks ? { ...result, tracks: null } : result
      this.playlists = this.playlists.some(p => p.id === row.id)
        ? this.playlists.map(p => p.id === row.id ? row : p)
        : [row, ...this.playlists].sort((a, b) => b.created_at - a.created_at)
    }
    this.version++
  }

  async refreshPlaylists(accept = () => true, reportError = true) {
    const lists = ++this.listRead
    const inScope = captureLibraryScope()
    const current = () => inScope() && lists === this.listRead && accept()
    try {
      const playlists = await api.playlists()
      if (!current()) return
      this.playlists = playlists
      this.version++
      return true
    } catch (e) {
      if (!current()) return
      if (reportError) toast.show(errorText(e))
      return false
    }
  }

  /** Ещё один свой плейлист можно (предел бесплатного `FREE_LIMITS.playlists`, когда пределы включены — в том числе
   *  в режиме тестирования Free). Нельзя — тост с причиной; уже созданные сверх предела не трогаются. */
  roomForPlaylist(tracks = 0): boolean {
    const issue = this.additionIssue(null, tracks)
    if (issue) {
      toast.show(issue)
      return false
    }
    if (canCreatePlaylist(this.playlists.length, mySubscription(), myQuotasOn())) return true
    toast.show(
      testFreeOn()
        ? `${t('Режим тестирования Free: без Sonar Deep до {n} своих плейлистов', { n: FREE_LIMITS.playlists })} ${quotaTestNote()}`
        : t('Без Sonar Deep до {n} своих плейлистов', { n: FREE_LIMITS.playlists }),
    )
    return false
  }

  additionIssue(pl: Playlist | null, count: number): string | null {
    const room = additionRoom(pl, myQuotasOn())
    if (room === null || count <= room) return null
    if (!pl) return t('В новый плейлист помещается до {n} треков', { n: FREE_ROWS })
    return room > 0
      ? t('Свободных мест в плейлисте — {n}', { n: room })
      : t('В плейлисте уже {n} треков или больше. Освободи место, чтобы добавить ещё один.', { n: FREE_ROWS })
  }

  async createPlaylist(name: string, tracks: Track[] = []) {
    if (!this.roomForPlaylist(tracks.length)) return null
    const scope = captureLibraryScope(), stamp = settings.verifiedProfileStamp()
    if (!stamp) {
      toast.show(t('Не удалось подтвердить аккаунт. Открой плейлист заново.'))
      return null
    }
    const current = () => scope() && settings.verifiedProfileStamp() === stamp
    try {
      const p = await api.createPlaylist(name, tracks, stamp)
      if (!current()) return null
      this.applyPlaylistReceipt(p, current)
      const refreshed = await this.refreshPlaylists(current, false)
      if (!current()) return null
      toast.show(receiptText(t('Плейлист «{name}» создан', { name: p.name }), refreshed))
      return p
    } catch (e) {
      if (current()) toast.show(errorText(e))
      return null
    }
  }

  private additions = new Map<string, Promise<void>>()

  async addToPlaylist(p: Playlist, tracks: Track[], sourceReady = () => true) {
    if (!tracks.length || !sourceReady()) return
    const current = captureLibraryScope()
    // Два быстрых добавления должны видеть результат друг друга при одном свободном месте.
    const prior = this.additions.get(p.id)
    const task = (async () => {
      if (prior) await prior
      if (current() && sourceReady()) await this.append(p, tracks, sourceReady)
    })()
    this.additions.set(p.id, task)
    try {
      await task
    } finally {
      if (this.additions.get(p.id) === task) this.additions.delete(p.id)
    }
  }

  private async append(p: Playlist, tracks: Track[], sourceReady: () => boolean) {
    const current = captureLibraryScope()
    try {
      const pos = (await api.getSetting<'start' | 'end'>('general.add_position').catch(() => null)) ?? 'start'
      if (!current() || !sourceReady()) return
      const destination = myQuotasOn() ? await api.playlist(p.id) : p
      if (!current() || !sourceReady() || destination.id !== p.id) return
      const issue = this.additionIssue(destination, tracks.length)
      if (issue) {
        toast.show(issue)
        return
      }
      await api.addToPlaylist(p.id, tracks, pos)
      if (!current()) return
      await this.refreshPlaylists()
      if (!current()) return
      toast.show(
        tracks.length === 1
          ? t('Добавлено в «{name}»', { name: p.name })
          : t('{tracks} добавлено в «{name}»', { tracks: tracksText(tracks.length), name: p.name }),
      )
    } catch (e) {
      if (current()) toast.show(errorText(e))
    }
  }

  /** «Убрать отмеченные» на экране дублей — одна правка, в тосте «Отменить». */
  async removeDuplicates(list: DupeListId, itemIds: string[]) {
    const current = captureLibraryScope()
    try {
      const removed = await api.removeDuplicates(list, itemIds)
      if (!current()) return
      await this.refreshRemoved(list)
      if (!current()) return
      const n = removed.items.length
      if (!n) return toast.show(t('Нечего убирать — список уже поменялся'))
      toast.show(t('Убрано {tracks}', { tracks: tracksText(n) }), UNDO_MS, {
        label: t('Отменить'),
        run: () => { if (current()) return this.restoreDuplicates(removed) },
      })
      return n
    } catch (e) {
      if (current()) toast.show(errorText(e))
    }
  }

  private async refreshRemoved(list: DupeListId) {
    const current = captureLibraryScope()
    if (list !== 'favorites') {
      const revision = this.version
      await this.refreshPlaylists()
      // Если не удалось перечитать карточки, сам открытый список всё равно устарел.
      if (current() && this.version === revision) this.version++
      return
    }
    await this.load(true)
    if (current()) this.version++
  }

  async restoreDuplicates(removed: RemovedDupes) {
    const current = captureLibraryScope()
    try {
      const n = await api.restoreDuplicates(removed)
      if (!current()) return
      await this.refreshRemoved(removed.list)
      if (!current()) return
      toast.show(n ? t('Вернул {tracks}', { tracks: tracksText(n) }) : t('Нечего возвращать'))
    } catch (e) {
      if (current()) toast.show(errorText(e))
    }
  }

  async removeFromPlaylist(id: string, itemIds: string[]) {
    const ids = [...new Set(itemIds.filter(Boolean))]
    if (!ids.length) return
    // Штатная транзакция сохраняет позицию и возвращает только реально удалённые вхождения.
    if (id.startsWith('pl_') && id.length > 3) return this.removeDuplicates(id as `pl_${string}`, ids)
    const current = captureLibraryScope()
    try {
      await api.removeFromPlaylist(id, ids)
      if (!current()) return
      await this.refreshPlaylists()
      if (current()) return ids.length
    } catch (e) {
      if (current()) toast.show(errorText(e))
    }
  }
}

export const library = new Library()
