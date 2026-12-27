// «В мои плейлисты» и «Сохранить очередь» (COMMUNITY Э10): копия своим плейлистом без подтверждения, тост с «Открыть».
// Имена и что брать из очереди — чистые правила `playlist-copy.ts` (зеркало iPhone `PlaylistCopy.swift`).
import { api, errorText, type Playlist, type Track } from './api'
import { settings } from './settings.svelte'
import { importScopeEpoch } from './import-scope'
import { receiptText } from './playlist-receipt'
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

const sourceWrites = new Set<string>()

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
  const key = o.source === undefined ? null : JSON.stringify([epoch, scopeToken, o.source])
  if (key && sourceWrites.has(key)) return null
  if (key) sourceWrites.add(key)
  try {
    const name = copyName(o.name, names(), t('копия'))
    // `import_create` помнит источник (`source_ref`): по нему второе нажатие и узнаёт, что уже сохраняли
    const p = o.source !== undefined
      ? await api.importCreate(name, o.source, o.tracks, scopeToken, undefined, false, true)
      : await api.createPlaylist(name, o.tracks, scopeToken)
    if (!current()) return null
    library.applyPlaylistReceipt(p, current)
    const refreshed = await library.refreshPlaylists(current, false)
    if (!current()) return null
    saved(p, receiptText(t('Сохранено в мои плейлисты'), refreshed))
    return p
  } catch (e) {
    if (current()) toast.show(errorText(e))
    return null
  } finally {
    if (key) sourceWrites.delete(key)
  }
}

/** Sheet/menu approvals keep their original native stamp even if a different owner opens the same id. */
export async function removeOwnedList(list: Playlist, stamp: string): Promise<boolean> {
  const epoch = importScopeEpoch()
  const current = () => !!stamp && epoch === importScopeEpoch() && stamp === importStamp()
  if (!current()) return false
  try {
    await api.deletePlaylist(list, stamp)
    if (!current()) return false
    library.applyPlaylistReceipt({ removed: list.id }, current)
    const refreshed = await library.refreshPlaylists(current, false)
    if (!current()) return false
    toast.show(receiptText(t('Плейлист «{title}» удалён', { title: list.name }), refreshed))
    return true
  } catch (e) {
    if (current()) toast.show(errorText(e))
    return false
  }
}

/** «Сохранить очередь»: вся сессия в порядке игры, имя «<откуда> · 1 дек». */
export async function saveQueue(selected?: ReadonlySet<number>): Promise<Playlist | null> {
  // Явный выбор сохраняем без усечения и со всеми повторами, включая соседние равные ref.
  const tracks = selected
    ? player.order.filter(i => selected.has(player.entryIds[i])).map(i => player.tracks[i])
    : queueTracks(player.tracks, player.order)
  if (selected && (tracks.length !== selected.size || tracks.some(track => !track))) return null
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
    library.applyPlaylistReceipt(p, current)
    const refreshed = await library.refreshPlaylists(current, false)
    if (!current()) return null
    saved(p, receiptText(selected ? t('Сохранено в мои плейлисты') : t('Очередь сохранена'), refreshed))
    return p
  } catch (e) {
    if (current()) toast.show(errorText(e))
    return null
  }
}
