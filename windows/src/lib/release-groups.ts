// Новинки пачкой (FIXES Э5в §2): один альбом — одно уведомление. Лента (`release_feed`) отдаёт релизы по одному, а у
// Яндекса / Spotify треки одного альбома приходили каждый своей строкой — и тостом на каждый. Здесь лента
// собирается в записи: треки одного альбома (`track.album.ref`) и сам альбом — одна запись «альбом · N треков»;
// треки без альбома (SoundCloud) одного исполнителя за один день — одна запись «выложил N треков»; одиночный — как был.
// Зеркало на iPhone — `ios/Sonar/Core/Home/Releases.swift` `ReleaseMath.group` (**правила менять в обоих местах**),
// общий пример — `release-groups.fixture.json`.
import type { ReleaseItem } from './api'

export interface ReleaseGroup {
  /** Ключ записи — его помнит «увидел / уведомили»: дописанные позже в альбом треки повторно не напоминают. */
  key: string
  /** `album` — альбом (открыть страницу), `tracks` — несколько треков исполнителя за день, `single` — один релиз. */
  kind: 'album' | 'tracks' | 'single'
  /** Что открыть: альбом — его ref, иначе — ref первого трека. */
  ref: string
  title: string
  artist: string
  cover_url: string | null
  /** Самая свежая дата в записи, `YYYY-MM-DD`. */
  released: string
  /** Сколько треков в записи (у альбома без треков в ленте — 0). */
  count: number
  items: ReleaseItem[]
}

const artistKey = (artist: string) => artist.trim().toLowerCase()

/** Ключ строки ленты: альбом и его треки — по альбому, трек без альбома — исполнитель + день. */
export function releaseKey(item: ReleaseItem): string {
  if (item.kind === 'album') return `album:${item.ref}`
  const album = item.track?.album
  if (album?.ref) return `album:${album.ref}`
  return `day:${artistKey(item.artist)}:${item.released}`
}

/** Лента → записи; порядок — как у первой строки записи в ленте (новые первыми). */
export function groupReleases(items: readonly ReleaseItem[]): ReleaseGroup[] {
  const byKey = new Map<string, ReleaseItem[]>()
  for (const item of items) {
    const key = releaseKey(item)
    const list = byKey.get(key)
    if (list) {
      if (!list.some((x) => x.ref === item.ref)) list.push(item)
    } else byKey.set(key, [item])
  }
  return [...byKey].map(([key, list]) => toGroup(key, list))
}

function toGroup(key: string, list: ReleaseItem[]): ReleaseGroup {
  const albumItem = list.find((x) => x.kind === 'album')
  const tracks = list.filter((x) => x.kind === 'track')
  const first = albumItem ?? list[0]
  const released = list.map((x) => x.released).sort().pop() ?? first.released
  const cover_url = first.cover_url ?? list.find((x) => x.cover_url)?.cover_url ?? null
  if (key.startsWith('album:')) {
    const album = albumItem ?? null
    const ref = album ? album.ref : (tracks[0].track?.album?.ref ?? tracks[0].ref)
    const title = album ? album.title : (tracks[0].track?.album?.title ?? tracks[0].title)
    // один трек альбома без самого альбома — обычный сингл: играет по тапу
    const single = !album && tracks.length === 1
    return {
      key,
      kind: single ? 'single' : 'album',
      ref: single ? tracks[0].ref : ref,
      title: single ? tracks[0].title : title,
      artist: first.artist,
      cover_url,
      released,
      count: tracks.length,
      items: list,
    }
  }
  return {
    key,
    kind: tracks.length > 1 ? 'tracks' : 'single',
    ref: first.ref,
    title: first.title,
    artist: first.artist,
    cover_url,
    released,
    count: tracks.length,
    items: list,
  }
}

/** Запись уже знакома, если знаком её ключ — или (память до группировки) все её строки. */
export function groupKnown(group: ReleaseGroup, known: ReadonlySet<string>): boolean {
  return known.has(group.key) || group.items.every((x) => known.has(x.ref))
}

/** Что запомнить о записи: ключ и все её строки (старая память по ref тоже узнаёт). */
export const groupMarks = (group: ReleaseGroup): string[] => [group.key, ...group.items.map((x) => x.ref)]
