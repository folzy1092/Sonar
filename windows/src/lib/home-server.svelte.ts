// Главная с сервером (этап 8): «Продолжить с другого устройства» и чарты Sonar.
// «Продолжить» только предлагает: пауза на одном устройстве не запускает другое (решение владельца, ROADMAP).
import { serverApi } from './server-api'
import { account } from './account.svelte'
import { offline } from './offline.svelte'
import type { Track } from './api'

export interface ChartTrack {
  ref: string
  title: string
  artist: string
  cover_url: string | null
  duration_ms: number | null
  plays: number
  listeners: number
}
/** Исполнитель недели: аватаров у сервера нет — обложка его самого слушаемого трека (`track_ref`). */
export interface ChartArtist {
  name: string
  plays: number
  listeners: number
  cover_url: string | null
  track_ref: string
}
export interface ChartAlbum {
  ref: string
  title: string
  artist: string
  cover_url: string | null
  plays: number
  listeners: number
}
export interface Charts {
  week: ChartTrack[]
  rising: ChartTrack[]
  fresh: ChartTrack[]
  /** С 2026-12-02; старый сервер их не шлёт. */
  artists?: ChartArtist[]
  albums?: ChartAlbum[]
}

/** Исполнитель чарта → его ref по треку: сначала совпадение имени, иначе первый исполнитель трека. */
export function artistRefOf(track: Pick<Track, 'artists'> | undefined, name: string): string | null {
  const list = (track?.artists ?? []).filter((a) => !!a.ref)
  const fold = (s: string) => s.trim().toLowerCase()
  return (list.find((a) => fold(a.name) === fold(name)) ?? list[0])?.ref ?? null
}
export interface Elsewhere {
  state: { ref: string; position_ms?: number; track?: Partial<Track> | null; queue?: string[] }
  updated_at: number
  device: { name: string | null; platform: 'windows' | 'ios' | 'android' | null }
}

/** Не старше суток и не тот же трек, что уже играет здесь, — тогда предлагаем. */
export const ELSEWHERE_FRESH_MS = 24 * 3600_000

export function shouldOffer(e: Elsewhere | null, currentRef: string | null, now: number): boolean {
  return !!e && now - e.updated_at < ELSEWHERE_FRESH_MS && e.state.ref !== currentRef && !!e.state.track?.title
}

/** Карточка трека из чарта / чужого состояния плеера → `Track` для плеера. */
export function asTrack(t: { ref: string; title?: string; artist?: string; cover_url?: string | null; duration_ms?: number | null }): Track {
  return {
    ref: t.ref,
    title: t.title ?? '',
    artist: t.artist ?? '',
    artists: [],
    album: null,
    duration_ms: t.duration_ms ?? 0,
    cover_url: t.cover_url ?? null,
    url: null,
    explicit: false,
    available: true,
  }
}

class HomeServer {
  charts = $state<Charts | null>(null)
  elsewhere = $state<Elsewhere | null>(null)
  /** Закрыли плашку — до следующего состояния с другого устройства. */
  dismissedAt = $state(0)

  get usable() {
    return account.signedIn && !offline.on
  }

  private loadedAt = 0

  /** `again` — фокус окна: не чаще раза в 15 с (чарты на сервере и так в кэше на 10 минут). */
  async load(again = false) {
    if (again && Date.now() - this.loadedAt < 15_000) return
    this.loadedAt = Date.now()
    if (!this.usable) {
      this.charts = null
      this.elsewhere = null
      return
    }
    const [c, e] = await Promise.all([
      serverApi<Charts>('GET', 'charts').catch(() => null),
      serverApi<Elsewhere | null>('GET', 'player/elsewhere').catch(() => null),
    ])
    this.charts = c
    this.elsewhere = e && typeof e === 'object' && 'state' in e ? e : null
  }
}

export const homeServer = new HomeServer()
