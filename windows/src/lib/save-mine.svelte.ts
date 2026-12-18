// «В мои плейлисты» и «Сохранить очередь» (COMMUNITY Э10): копия своим плейлистом без подтверждения, тост с «Открыть».
// Имена и что брать из очереди — чистые правила `playlist-copy.ts` (зеркало iPhone `PlaylistCopy.swift`).
import { api, errorText, type Playlist, type Track } from './api'
import { library } from './library.svelte'
import { toast } from './toast.svelte'
import { lang, t } from './i18n.svelte'
import { router } from '../app/router.svelte'
import { player } from '../player/player.svelte'
import { copyName, freeName, queueName, queueOrigin, queueTracks } from './playlist-copy'

const TOAST_MS = 4000

const names = () => library.playlists.map((p) => p.name)
const open = (p: Playlist) => ({ label: t('Открыть'), run: () => router.go('playlist', p.id) })

function saved(p: Playlist, text = t('Сохранено в мои плейлисты')) {
  toast.show(text, TOAST_MS, open(p))
}

/** Простая копия треков своим плейлистом: «<название> (копия)», занято — с номером. */
async function plainCopy(name: string, tracks: Track[]): Promise<Playlist | null> {
  if (!library.roomForPlaylist()) return null
  try {
    const p = await api.createPlaylist(copyName(name, names(), t('копия')), tracks)
    await library.refreshPlaylists()
    saved(p)
    return p
  } catch (e) {
    toast.show(errorText(e))
    return null
  }
}

export interface SaveMine {
  /** Название оригинала. */
  name: string
  tracks: Track[]
  /** Откуда (`scpl:…`, `sonar:p/<код>`): уже сохраняли — не плодим копию молча, а спрашиваем тостом. */
  source?: string
}

/** Одна кнопка ⊕ «В мои плейлисты». Свой плейлист, подборка, сет — всегда новая копия; сервис и ссылка — один раз,
 *  второй — тост «Уже в твоих плейлистах» с «Открыть» и «Ещё копия». → созданный плейлист (или null). */
export async function saveToMine(o: SaveMine): Promise<Playlist | null> {
  if (!o.source) return plainCopy(o.name, o.tracks)
  const have = library.playlists.find((p) => p.source_ref === o.source)
  if (have) {
    toast.show(t('Уже в твоих плейлистах'), TOAST_MS, open(have), { label: t('Ещё копия'), run: () => plainCopy(o.name, o.tracks) })
    return null
  }
  if (!library.roomForPlaylist()) return null
  try {
    const name = copyName(o.name, names(), t('копия'))
    // `import_create` помнит источник (`source_ref`): по нему второе нажатие и узнаёт, что уже сохраняли
    const p = await api.importCreate(name, o.source, o.tracks)
    await library.refreshPlaylists()
    saved(p)
    return p
  } catch (e) {
    toast.show(errorText(e))
    return null
  }
}

/** «Сохранить очередь»: вся сессия в порядке игры, имя «<откуда> · 1 дек». */
export async function saveQueue(): Promise<Playlist | null> {
  const tracks = queueTracks(player.tracks, player.order)
  if (!tracks.length || !library.roomForPlaylist()) return null
  const origin = queueOrigin(player.context, player.contextTitle)
  const from = origin.kind === 'wave' ? 'Sonar Mix' : origin.kind === 'mix' ? origin.title : t('Очередь')
  try {
    const p = await api.createPlaylist(freeName(queueName(from, new Date(), lang()), names()), $state.snapshot(tracks) as Track[])
    await library.refreshPlaylists()
    saved(p, t('Очередь сохранена'))
    return p
  } catch (e) {
    toast.show(errorText(e))
    return null
  }
}
