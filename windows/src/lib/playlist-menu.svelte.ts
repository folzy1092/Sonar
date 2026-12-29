// Меню плейлиста — правый клик по плитке в медиатеке: плейлист сервиса (SoundCloud / Яндекс) или свой
// плейлист Sonar. Одно на окно, открывается и закрывается только кликом (правило владельца), как меню трека.
import { playableEntries } from './playlist-access'
import { myQuotasOn } from './my-subscription.svelte'
import { api, errorText, type Playlist, type ServicePlaylist, type Track } from './api'
import { offline } from './offline.svelte'
import { importScopeEpoch, onImportScopeChange } from './import-scope'
import { t } from './i18n.svelte'
import { toast } from './toast.svelte'

/** Repair belongs to the currently opened list, not to an arbitrary tile or another account. */
export interface PlaylistPageActions {
  anchor: HTMLElement
  repairState: () => { count: number; disabledReason: string }
  repair: () => void
}

class PlaylistMenu {
  target = $state<ServicePlaylist | null>(null)
  /** Любимые (тогда `target` и `own` пусты). */
  fav = $state(false)
  /** Свой плейлист Sonar (тогда `target` пуст). */
  own = $state<Playlist | null>(null)
  x = $state(0)
  y = $state(0)
  pageActions = $state.raw<PlaylistPageActions | null>(null)

  open(p: ServicePlaylist, x: number, y: number) {
    this.pageActions = null
    this.fav = false
    this.own = null
    this.target = p
    this.x = x
    this.y = y
  }

  openOwn(p: Playlist, x: number, y: number, pageActions: PlaylistPageActions | null = null) {
    this.pageActions = pageActions
    this.fav = false
    this.target = null
    this.own = p
    this.x = x
    this.y = y
  }

  openFav(x: number, y: number, pageActions: PlaylistPageActions | null = null) {
    this.pageActions = pageActions
    this.target = null
    this.own = null
    this.fav = true
    this.x = x
    this.y = y
  }

  // Svelte пересчитывает own и target сразу при close(). Сначала читаем данные для действия.
  runAndClose(action: () => void) {
    try {
      action()
    } finally {
      this.close()
    }
  }

  close() {
    this.pageActions = null
    this.fav = false
    this.target = null
    this.own = null
  }
}

export const playlistMenu = new PlaylistMenu()
onImportScopeChange(() => playlistMenu.close())

/** Список мог поменяться, поэтому при каждом действии читаем его заново. */
export async function withOwn(fn: (tracks: Track[], pl: Playlist) => unknown, done?: string, allowEmpty = false) {
  const pl = playlistMenu.own
  if (!pl) return
  const epoch = importScopeEpoch()
  playlistMenu.close()
  try {
    const full = await api.playlist(pl.id)
    if (epoch !== importScopeEpoch() || pl.id !== full.id) return
    const tracks = full.tracks ?? []
    if (!tracks.length && !allowEmpty) return toast.show(t('В плейлисте нет треков'))
    const result = await fn(tracks, full)
    if (epoch !== importScopeEpoch()) return
    if (typeof result === 'string') toast.show(result)
    else if (done) toast.show(done)
  } catch (e) {
    if (epoch === importScopeEpoch()) toast.show(errorText(e))
  }
}

export function withPlayableOwn(fn: Parameters<typeof withOwn>[0], done?: string) {
  return withOwn((_, full) => {
    const entries = offline.only(playableEntries(full, myQuotasOn()))
    if (!entries.length) return offline.on && !offline.only(full.tracks ?? []).length
      ? t('Офлайн: здесь ничего нет') : t('За лимитом этого плейлиста')
    return fn(entries, full)
  }, done)
}

/** Действие с Любимыми: треки берутся из базы при каждом действии. */
export async function withFav(fn: (tracks: Track[]) => unknown, done?: string) {
  if (!playlistMenu.fav) return
  const epoch = importScopeEpoch()
  playlistMenu.close()
  try {
    const tracks = await api.favorites()
    if (epoch !== importScopeEpoch()) return
    if (!tracks.length) return toast.show(t('В Любимых пока пусто'))
    const result = await fn(tracks)
    if (epoch !== importScopeEpoch()) return
    if (typeof result === 'string') toast.show(result)
    else if (done) toast.show(done)
  } catch (e) {
    if (epoch === importScopeEpoch()) toast.show(errorText(e))
  }
}

export function withPlayableFav(fn: Parameters<typeof withFav>[0], done?: string) {
  return withFav(tracks => {
    const available = offline.only(tracks)
    return available.length ? fn(available) : t('Офлайн: здесь ничего нет')
  }, done)
}
