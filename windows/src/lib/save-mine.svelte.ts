// «В мои плейлисты» и «Сохранить очередь» (COMMUNITY Э10): копия своим плейлистом без подтверждения, тост с «Открыть».
// Имена и что брать из очереди — чистые правила `playlist-copy.ts` (зеркало iPhone `PlaylistCopy.swift`).
import { api, errorText, type Playlist, type Track } from './api'
import { settings } from './settings.svelte'
import { importScopeEpoch } from './import-scope'
import { library } from './library.svelte'
import { toast } from './toast.svelte'
import { lang, t } from './i18n.svelte'
import { router } from '../app/router.svelte'
import { player } from '../player/player.svelte'
import { copyName, freeName, queueName, queueOrigin, queueTracks } from './playlist-copy'

const TOAST_MS = 4000

const names = () => library.playlists.map((p) => p.name)
function open(p: Playlist) {
  const epoch = importScopeEpoch()
  return { label: t('Открыть'), run: () => { if (epoch === importScopeEpoch()) router.go('playlist', p.id) } }
}

function saved(p: Playlist, text = t('Сохранено в мои плейлисты')) {
  toast.show(text, TOAST_MS, open(p))
}

export type SaveMine = {
  /** Название оригинала. */
  name: string
  tracks: Track[]
  /** Откуда (`scpl:…`, `sonar:p/<код>`): уже сохраняли — не плодим копию молча, а спрашиваем тостом. */
} & ({ source: string; scopeToken: string } | { source?: undefined; scopeToken?: string })

export const importStamp = () => settings.verifiedProfileStamp() ?? ''

/** Одна кнопка ⊕ «В мои плейлисты». Свой плейлист, подборка, сет — всегда новая копия; сервис и ссылка — один раз,
 *  второй — тост «Уже в твоих плейлистах» с «Открыть» и «Ещё копия». → созданный плейлист (или null). */
export async function saveToMine(o: SaveMine): Promise<Playlist | null> {
  const epoch = importScopeEpoch()
  const scopeToken = o.scopeToken ?? importStamp()
  if (!scopeToken) {
    toast.show(t('Аккаунт изменился. Начни перенос заново.'))
    return null
  }
  const current = () => epoch === importScopeEpoch() && scopeToken === importStamp()
  if (!current()) return null
  const have = o.source && library.playlists.find((p) => p.source_ref === o.source)
  if (have) {
    toast.show(t('Уже в твоих плейлистах'), TOAST_MS, open(have), {
      label: t('Ещё копия'),
      run: () => current() && saveToMine({ name: o.name, tracks: o.tracks, scopeToken }),
    })
    return null
  }
  if (!library.roomForPlaylist(o.tracks.length)) return null
  try {
    const name = copyName(o.name, names(), t('копия'))
    // `import_create` помнит источник (`source_ref`): по нему второе нажатие и узнаёт, что уже сохраняли
    const p = o.source !== undefined
      ? await api.importCreate(name, o.source, o.tracks, scopeToken)
      : await api.createPlaylist(name, o.tracks, scopeToken)
    if (!current()) return null
    await library.refreshPlaylists(current)
    if (!current()) return null
    saved(p)
    return p
  } catch (e) {
    if (current()) toast.show(errorText(e))
    return null
  }
}

/** «Сохранить очередь»: вся сессия в порядке игры, имя «<откуда> · 1 дек». */
export async function saveQueue(): Promise<Playlist | null> {
  const tracks = queueTracks(player.tracks, player.order)
  if (!tracks.length || !library.roomForPlaylist(tracks.length)) return null
  const epoch = importScopeEpoch()
  const scopeToken = importStamp()
  if (!scopeToken) {
    toast.show(t('Аккаунт изменился. Начни перенос заново.'))
    return null
  }
  const current = () => epoch === importScopeEpoch() && scopeToken === importStamp()
  const origin = queueOrigin(player.context, player.contextTitle)
  const from = origin.kind === 'wave' ? 'Sonar Mix' : origin.kind === 'mix' ? origin.title : t('Очередь')
  try {
    const p = await api.createPlaylist(freeName(queueName(from, new Date(), lang()), names()), $state.snapshot(tracks) as Track[], scopeToken)
    if (!current()) return null
    await library.refreshPlaylists(current)
    if (!current()) return null
    saved(p, t('Очередь сохранена'))
    return p
  } catch (e) {
    if (current()) toast.show(errorText(e))
    return null
  }
}
