// Главная с сервером (этап 8): «Продолжить с другого устройства» и чарты Sonar.
// «Продолжить» только предлагает: пауза на одном устройстве не запускает другое (решение владельца, ROADMAP).
import { serverApi } from './server-api'
import { account } from './account.svelte'
import { offline } from './offline.svelte'
import { api, type Track } from './api'
import { assemble, handoffPlan, missingRefs } from './queue-handoff'
import { myQuotasOn } from './my-subscription.svelte'
import { ordinaryAccess } from './playlist-access'
import { ownList, uniqueWindow } from '../player/playlist-queue'
import { captureLibraryScope, onLibraryScopeChange } from './library-scope'
import { batches } from './track-backfill'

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
/** Карточка трека очереди из кэша сервера (`GET /player/elsewhere` `tracks`). */
export interface QueueCard {
  ref: string
  title: string
  artist: string
  duration_ms: number | null
  cover_url: string | null
  album?: { ref: string; title: string }
}
export interface Elsewhere {
  state: {
    ref: string
    position_ms?: number
    context?: string | null
    track?: Partial<Track> | null
    queue?: string[]
    queue_index?: number | null
    /** Вся длина очереди там; окно `queue` — до 200 ref. С 2026-12-02. */
    queue_total?: number
  }
  /** Карточки треков окна, которые сервер знает. С 2026-12-02. */
  tracks?: QueueCard[]
  updated_at: number
  device: { name: string | null; platform: 'windows' | 'macos' | 'ios' | 'android' | null }
}

/** Не старше суток и не тот же трек, что уже играет здесь, — тогда предлагаем. */
export const ELSEWHERE_FRESH_MS = 24 * 3600_000

export function shouldOffer(e: Elsewhere | null, currentRef: string | null, now: number): boolean {
  return !!e && now - e.updated_at < ELSEWHERE_FRESH_MS && typeof e.state?.ref === 'string' && !!e.state.ref &&
    e.state.ref !== currentRef && !!e.state.track?.title && (!e.state.track.ref || e.state.track.ref === e.state.ref)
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

/** Сколько ref за один `fill_tracks` (`FILL_TRACKS_MAX` в commands.rs). Нажали «Продолжить» — ждут музыку,
 *  поэтому пачки подряд, без паузы фоновой очереди дозаполнения: окно в 200 ref — максимум 4 запроса. */
const HANDOFF_FILL = 50
/** Дольше сервисы не ждём: играем то, что успело прийти, остальное выпадает. У reqwest нет общего таймаута,
 *  а зависший SoundCloud не должен держать кнопку. */
export const HANDOFF_WAIT_MS = 3000

const late = (ms: number) => new Promise<null>((done) => setTimeout(() => done(null), ms))

/** Очередь с другого устройства: карточки — сначала свои из кэша (там ссылки и исполнители), потом серверные,
 *  недостающие — у сервиса за `waitMs`; ref, который так и не нашёлся, выпадает (правила — `queue-handoff.ts`). */
export async function handoffQueue(e: Elsewhere, waitMs = HANDOFF_WAIT_MS): Promise<{ tracks: Track[]; index: number; more: number; blocked?: 'unknown' | 'limit' }> {
  const deadline = Date.now() + waitMs
  const plan = handoffPlan(e.state)
  const playlist = ownList(e.state.context ?? null)
  if (playlist && myQuotasOn()) {
    // Контекст старых устройств общий для окна. До сетевого поиска карточек
    // нужен единственный непрерывный участок именно этого локального списка.
    const current = captureLibraryScope()
    const list = await api.playlist(playlist).catch(() => null)
    const unknown = { tracks: [], index: 0, more: 0, blocked: 'unknown' as const }
    const limited = myQuotasOn()
    if (!current() || offline.on || !list?.tracks || list.id !== playlist || !limited) return unknown
    const access = ordinaryAccess(list, list.tracks, limited)
    if (access) {
      const first = uniqueWindow(plan.refs, list)
      if (first === null) return unknown
      const rows = list.tracks.slice(first, first + plan.refs.length)
      if (!access.allows(rows[plan.index].item_id)) return { ...unknown, blocked: 'limit' }
      return { tracks: access.queue(rows), index: plan.index, more: plan.more }
    }
  }
  const cards = new Map<string, Track>()
  for (const c of e.tracks ?? []) {
    if (c && typeof c.ref === 'string' && c.title) cards.set(c.ref, { ...asTrack(c), album: c.album ?? null })
  }
  const local = await api.cachedTracks(plan.refs).catch(() => [] as Track[])
  for (const t of local) if (t.title) cards.set(t.ref, t)
  for (const chunk of batches(missingRefs(plan, cards), HANDOFF_FILL)) {
    const left = deadline - Date.now()
    if (left <= 0) break
    const got = await Promise.race([api.fillTracks(chunk).catch(() => null), late(left)])
    if (!got) break
    for (const t of got.tracks) if (t.title) cards.set(t.ref, t)
  }
  const current = asTrack({ ...e.state.track, ref: e.state.ref })
  return { ...assemble(plan, cards, current), more: plan.more }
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
  private request = 0

  constructor() {
    onLibraryScopeChange(changed => {
      this.request++
      this.loadedAt = 0
      if (changed) {
        this.charts = this.elsewhere = null
        this.dismissedAt = 0
      }
    })
  }

  /** `again` — фокус окна: не чаще раза в 15 с (чарты на сервере и так в кэше на 10 минут). */
  async load(again = false) {
    // При прямой смене профиля signedIn остаётся true. Подписываем эффект
    // Главной и на номер сессии, чтобы сразу запросить новую карточку.
    const session = account.sessionGeneration
    if (again && this.usable && Date.now() - this.loadedAt < 15_000) return
    const id = ++this.request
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
    if (id !== this.request || session !== account.sessionGeneration || !this.usable) return
    this.charts = c
    this.elsewhere = e && typeof e === 'object' && 'state' in e ? e : null
  }
}

export const homeServer = new HomeServer()
