// Локальные файлы (Система → Хранилище → «Папки с музыкой», local/ в Rust): чистые помощники для
// строк треков — без Tauri, чтобы проверялись тестами.
import { isLocalRef } from './services'

interface TrackLike {
  ref: string
  title: string
  artist: string
  available: boolean
}

/** Файл с этого компьютера пропал с диска (флешка вынута, удалён) — строка серая «Файл не найден». */
export function isMissingLocal(track: TrackLike): boolean {
  return !track.available && isLocalRef(track.ref)
}

/**
 * Очередь без пропавших файлов (флешка вынута, файл удалён): иначе плеер встал бы на таком треке
 * с ошибкой вместо перехода дальше. `index` сдвигается на тот же трек, а если пропал он сам — на
 * следующий живой. `keep` — ещё одно условие (офлайн-режим: только то, что играет без сети).
 * Пустой список — играть нечего.
 */
export function playableQueue<T extends TrackLike>(
  tracks: readonly T[],
  index: number,
  keep: (t: T) => boolean = () => true,
): { tracks: T[]; index: number } {
  const ok = (t: T) => !isMissingLocal(t) && keep(t)
  const kept = tracks.filter(ok)
  const before = tracks.slice(0, Math.max(0, index)).filter(ok).length
  return { tracks: kept, index: Math.min(before, Math.max(0, kept.length - 1)) }
}

/** Запрос для «Найти в сервисах»: «исполнитель название» без лишних пробелов. */
export function servicesQuery(track: Pick<TrackLike, 'title' | 'artist'>): string {
  return `${track.artist} ${track.title}`.replace(/\s+/g, ' ').trim()
}

/** Поиск версий принимает только ограниченный текст: ни URI, ни адрес сервиса не резолвятся. */
export function validVersionSearchText(query: string): boolean {
  return !!query.trim() && query.length <= 512 &&
    !/[\u0000-\u001f\u007f]|\b[a-z][a-z0-9+.-]*:\/\/|\b(?:spotify|sonar):|\b[a-z]:[\\/]|\\\\|\bwww\.|(?:soundcloud\.com|music\.yandex\.|open\.spotify\.com|play\.spotify\.com|snd\.sc|youtube\.com|youtu\.be|music\.apple\.com|itunes\.apple\.com|deezer\.com|deezer\.page\.link|vk\.com|vk\.ru|vk\.cc|try-sonar\.ru)/i.test(query)
}

/** Поиск версий — только явные метаданные, не эвристика «clean/explicit». */
export function trackVersionsQuery(track: Pick<TrackLike, 'title' | 'artist'>): string | null {
  const query = servicesQuery(track)
  if (!track.title.trim() || !track.artist.trim() || !validVersionSearchText(query)) return null
  // Search the base title only for a separately marked terminal rating qualifier.
  // This broadens the query, does not identify a recording or alter its saved title.
  const title = track.title.replace(/\s+/g, ' ').trim()
  const stem = title.replace(/\s*(?:\((?:Clean|Censored|Explicit)\)|\[(?:Clean|Censored|Explicit)\])$/i, '').trim()
  return stem ? servicesQuery({ artist: track.artist, title: stem }) : query
}

/** Исполнитель в строке: у файла без тегов он пустой — тогда пусто, а подпись даёт вызывающий. */
export function hasArtist(track: Pick<TrackLike, 'artist'>): boolean {
  return track.artist.trim().length > 0
}

/** Путь папки для сравнения: без хвостового разделителя, на Windows — без учёта регистра. */
function folderKey(dir: string): string {
  const trimmed = dir.trim().replace(/[\\/]+$/, '')
  return /^[a-z]:/i.test(trimmed) || trimmed.includes('\\') ? trimmed.toLowerCase() : trimmed
}

/** «+» в «Папках с музыкой»: новый список с папкой; пустой путь или папка уже есть — null. */
export function addFolder(folders: readonly string[], dir: string): string[] | null {
  const clean = dir.trim()
  if (!clean || folders.some((f) => folderKey(f) === folderKey(clean))) return null
  return [...folders, clean]
}

/** «−»: новый список без папки. */
export function removeFolder(folders: readonly string[], dir: string): string[] {
  return folders.filter((f) => f !== dir)
}
