// Входящие от друзей (docs/PACK_2.md §12–§13): реакции на «сейчас играет» и предложения в очередь.
// Чистые правила без Svelte и сети; состояние и доставка — `inbox.svelte.ts`. Сервер — `server/sonar/inbox.py`.

import type { Track } from './api'

/** Те же шесть, что `inbox.EMOJI` на сервере. */
export const REACTIONS = ['🔥', '❤️', '😂', '😮', '😢', '👀'] as const
export type InboxAnswer = 'next' | 'queue' | 'no'

export const INBOX_KEEP_MS = 7 * 86_400_000
/** Не чаще раза в 30 с от одного к одному — сервер ответит 429, кнопки гасим заранее. */
export const REACT_GAP_MS = 30_000

export interface InboxCard {
  ref: string
  title: string
  artist: string
  cover_url: string | null
  duration_ms?: number
}

export interface InboxItem {
  id: string
  kind: 'reaction' | 'suggestion'
  from: { username: string; display_name: string }
  track: InboxCard | null
  emoji: string | null
  answer: InboxAnswer | null
  created_at: number
  updated_at: number
  read_at?: number | null
  /** Только в ответе `POST /suggestions/{id}/answer`: так уже ответили (другое устройство, повтор) — в очередь не ставить. */
  repeat?: boolean
}

export function cardTrack(c: InboxCard): Track {
  return {
    ref: c.ref,
    title: c.title,
    artist: c.artist,
    artists: [],
    album: null,
    duration_ms: c.duration_ms ?? 0,
    cover_url: c.cover_url,
    url: null,
    explicit: false,
    available: true,
  }
}

export function trackCard(t: Pick<Track, 'ref' | 'title' | 'artist' | 'cover_url' | 'duration_ms'>): InboxCard {
  return { ref: t.ref, title: t.title, artist: t.artist, cover_url: t.cover_url, duration_ms: t.duration_ms }
}

/** Слить свежие элементы со старыми: по id побеждает больший `updated_at`; новые сверху. */
export function mergeItems(old: readonly InboxItem[], fresh: readonly InboxItem[]): InboxItem[] {
  const byId = new Map(old.map((i) => [i.id, i]))
  for (const i of fresh) {
    const was = byId.get(i.id)
    if (!was || i.updated_at >= was.updated_at) byId.set(i.id, i)
  }
  return [...byId.values()].sort((a, b) => b.created_at - a.created_at || (a.id < b.id ? -1 : 1))
}

/** Курсор для `GET /inbox?since=`. */
export function cursor(items: readonly InboxItem[]): number {
  return items.reduce((m, i) => Math.max(m, i.updated_at), 0)
}

/** Сохраняем событие без карточки, чтобы можно было прочитать его и вернуться в ленту. */
export function eventSections(items: readonly InboxItem[], now: number) {
  const events = items.filter(i => now - i.created_at < INBOX_KEEP_MS)
  return (['reaction', 'suggestion'] as const).map(kind => ({
    kind, rows: events.filter(i => i.kind === kind),
  })).filter(section => section.rows.length)
}

export function recent(items: readonly InboxItem[], now: number): InboxItem[] {
  return items.filter((i) => now - i.created_at < INBOX_KEEP_MS && !!i.track)
}

/** Предложения, на которые ещё не ответили, — старые первыми (карточки показываем по одной). */
export function pending(items: readonly InboxItem[], now: number): InboxItem[] {
  return recent(items, now)
    .filter((i) => i.kind === 'suggestion' && i.answer === null)
    .sort((a, b) => a.created_at - b.created_at)
}

/** Можно ли уже снова реагировать этому другу. */
/** Реакции из свежей пачки, которых ещё не было, — для тоста после опроса (как iPhone `newReactions`). */
export function newReactions(old: readonly InboxItem[], fresh: readonly InboxItem[]): InboxItem[] {
  const known = new Set(old.map((i) => i.id))
  return fresh.filter((i) => i.kind === 'reaction' && !i.read_at && !known.has(i.id))
}

export function canReact(lastSent: number | undefined, now: number): boolean {
  return lastSent === undefined || now - lastSent >= REACT_GAP_MS
}
