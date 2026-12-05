// Что делает клик по вложению в сообщении и по строке в карточке итогов (NOT_AI №28: что выглядит кликабельным —
// кликается; что не кликается — без наведения). Чистое решение без DOM и плеера: исполняют его ChatView и RecapCardBody.
import type { Track, TrackStat } from './api'
import type { DMAttachment } from './dm/dm-core'

export type AttachmentAction =
  | { do: 'play-track'; ref: string }
  /** Плейлист по коду из `sonar://playlist/<код>` — страница `shared` (SharedListPage). */
  | { do: 'open-shared'; code: string }
  /** Приглашение в комнату — вкладка «Комната» (комнату выбирает владелец вкладки). */
  | { do: 'open-room' }
  | { do: 'none' }

export function attachmentAction(a: DMAttachment): AttachmentAction {
  if (a.kind === 'track') return a.ref ? { do: 'play-track', ref: a.ref } : { do: 'none' }
  if (a.kind === 'playlist') return a.id ? { do: 'open-shared', code: a.id } : { do: 'none' }
  return { do: 'open-room' }
}

/** Вложение выглядит кликабельным (рука, наведение), только если у клика есть действие. */
export const isAttachmentClickable = (a: DMAttachment) => attachmentAction(a).do !== 'none'

/** Карточка итогов: у исполнителя без ссылки на страницу (`ref` null — не из сервиса) клика нет. */
export type ArtistAction = { do: 'open-artist'; ref: string } | { do: 'none' }

export function artistAction(ref: string | null | undefined): ArtistAction {
  return ref ? { do: 'open-artist', ref } : { do: 'none' }
}

/** Строка топа итогов → трек для плеера (длительность и сервисные поля неизвестны — играет сервис по ref). */
export function trackFromStat(s: Pick<TrackStat, 'ref' | 'title' | 'artist' | 'cover_url'>): Track {
  return { ref: s.ref, title: s.title, artist: s.artist, artists: [], album: null, duration_ms: 0, cover_url: s.cover_url, url: null, explicit: false, available: true }
}
