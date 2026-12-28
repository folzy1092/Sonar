// Локальный снимок очереди для восстановления после аварии (docs/RELIABILITY_7.md п.7): чистая логика без плеера и Tauri.
// Хранилище — Rust (`player_snapshot_*`, две ячейки cur / prev с контрольной суммой, счётчик попыток восстановления).
// Менять во всех местах: Windows (этот файл), iOS (`Playback/PlaybackSnapshot.swift`), Android (`playback/PlaybackService.kt`).
import { albumRow, albumNumber } from './continue-context'
import { saveOrigins, validOrigins, type SavedOrigin } from './playlist-queue'
import type { Repeat, Track } from '../lib/api'

export const SNAPSHOT_VERSION = 2
/** Больше треков не храним: окно вокруг текущего (как на iPhone — 50 прошлых, остальное вперёд). */
export const MAX_SNAPSHOT_TRACKS = 2000
export const SNAPSHOT_PAST_KEEP = 50
/** Как часто обновляем позицию во время воспроизведения, мс. */
export const SNAPSHOT_INTERVAL_MS = 10_000
/** Столько незавершённых восстановлений подряд — и очередь не поднимаем, чистим снимки. */
export const MAX_RESTORE_ATTEMPTS = 2

/** Тело снимка v2 (строка JSON в `player_snapshot_save`). `shuffle_order` — порядок игры: индексы в `tracks`,
 *  нет поля — порядок обычный. `auto` — отметки «похожих» автоплея (необязательное поле). */
export interface SnapshotBody {
  v: 2
  account: string
  seq: number
  saved_at: number
  tracks: Track[]
  index: number
  position_ms: number
  shuffle: boolean
  shuffle_order?: number[]
  repeat: Repeat
  context: string | null
  context_title: string | null
  auto?: string[]
  auto_indices?: number[]
  manual_indices?: number[]
  pinned_indices?: number[]
  playlist_entries?: SavedOrigin[]
  album_rows?: number[]
}

/** Ответ `player_snapshot_load`: ячейки с битой контрольной суммой Rust уже отдал как null, `attempts` — до увеличения. */
export interface SnapshotLoad {
  cur: string | null
  prev: string | null
  cur_seq: number | null
  attempts: number
  /** Были ли у аккаунта строки снимков до этого вызова (даже битые). Нет — снимков ещё не писали. */
  existed: boolean
}

export interface SnapshotInput {
  account: string
  seq: number
  savedAt: number
  /** Треки в порядке списка (с повторами); порядок игры — `order`, текущий — `order[pos]`. */
  tracks: readonly Track[]
  order: readonly number[]
  pos: number
  positionMs: number
  shuffle: boolean
  repeat: Repeat
  context: string | null
  contextTitle: string | null
  autoRefs: Iterable<string>
  autoIndices?: ReadonlySet<number>
  manualIndices?: ReadonlySet<number>
  pinnedIndices?: ReadonlySet<number>
}

/** Параметры адреса вроде токена или подписи — в снимок не идут. */
const SECRET_PARAM = /token|sig|key|auth|secret|session|password|jwt/i

function stripSecrets(url: string | null | undefined): string | null {
  if (typeof url !== 'string' || !url) return null
  try {
    const u = new URL(url)
    for (const name of [...u.searchParams.keys()]) if (SECRET_PARAM.test(name)) u.searchParams.delete(name)
    return u.toString()
  } catch {
    // не абсолютный адрес: с параметрами, похожими на секрет, выбрасываем всё после «?»
    const q = url.indexOf('?')
    return q >= 0 && SECRET_PARAM.test(url.slice(q)) ? url.slice(0, q) : url
  }
}

/** Трек для снимка: без временного адреса потока (`url`) и секретов в адресах картинок. */
export function sanitizeTrack(t: Track): Track {
  const out: Track = {
    ref: t.ref,
    title: t.title,
    artist: t.artist,
    artists: Array.isArray(t.artists)
      ? t.artists.map((a) => ({ ref: a.ref, name: a.name, avatar_url: stripSecrets(a.avatar_url) }))
      : [],
    album: t.album ? { ref: t.album.ref, title: t.album.title } : null,
    duration_ms: t.duration_ms,
    cover_url: stripSecrets(t.cover_url),
    url: null,
    explicit: !!t.explicit,
    available: t.available !== false,
  }
  if (typeof t.plays === 'number') out.plays = t.plays
  if (t.why) out.why = t.why
  return out
}

/** Индексы окна в порядке игры: не больше `MAX_SNAPSHOT_TRACKS`, прошлых не больше `SNAPSHOT_PAST_KEEP`. */
function windowOf(order: readonly number[], pos: number): { start: number; end: number } {
  if (order.length <= MAX_SNAPSHOT_TRACKS) return { start: 0, end: order.length }
  const start = Math.max(0, Math.min(pos - SNAPSHOT_PAST_KEEP, order.length - MAX_SNAPSHOT_TRACKS))
  return { start, end: start + MAX_SNAPSHOT_TRACKS }
}

const isIdentity = (order: readonly number[]) => order.every((v, i) => v === i)

/** Позиция для записи: не меньше нуля и не больше длительности из метаданных (поток может быть длиннее — иначе
 *  `parseSnapshot` отбросил бы всё тело). Длительность неизвестна (0) — без верхней границы. */
function clampPosition(positionMs: number, durationMs: number): number {
  const ms = Math.max(0, Math.round(positionMs))
  return durationMs > 0 ? Math.min(ms, durationMs) : ms
}

/** Состояние плеера → тело снимка. Пустая очередь или битый порядок — null (писать нечего). */
export function buildSnapshot(input: SnapshotInput, fullQueue = false): SnapshotBody | null {
  const { tracks, order, pos } = input
  if (!tracks.length || order.length !== tracks.length || pos < 0 || pos >= order.length) return null
  const { start, end } = fullQueue ? { start: 0, end: order.length } : windowOf(order, pos)
  const kept = order.slice(start, end)
  const keptSet = new Set(kept)
  // старые индексы → новые: треки остаются в порядке списка, выброшенные выпадают
  const remap = new Map<number, number>()
  const list: Track[] = []
  tracks.forEach((t, i) => {
    if (!keptSet.has(i)) return
    remap.set(i, list.length)
    list.push(sanitizeTrack(t))
  })
  const newOrder = kept.map((i) => remap.get(i)!)
  const index = remap.get(order[pos])
  if (index === undefined || newOrder.some((v) => v === undefined)) return null
  const have = new Set(list.map((t) => t.ref))
  const auto = [...input.autoRefs].filter((r) => have.has(r))
  const body: SnapshotBody = {
    v: SNAPSHOT_VERSION,
    account: input.account,
    seq: input.seq,
    saved_at: input.savedAt,
    tracks: list,
    index,
    position_ms: clampPosition(input.positionMs, list[index].duration_ms),
    shuffle: input.shuffle,
    repeat: input.repeat,
    context: input.context,
    context_title: input.contextTitle,
  }
  const origins = saveOrigins([...remap.keys()].map(i => tracks[i]))
  if (origins.length) body.playlist_entries = origins
  if (input.context?.startsWith('album:')) {
    const numbers = [...remap.keys()].map(i => albumNumber(tracks[i], input.context))
    if (numbers.some(Boolean)) body.album_rows = numbers
  }
  if (!isIdentity(newOrder)) body.shuffle_order = newOrder
  if (auto.length) body.auto = auto
  const project = (indices: ReadonlySet<number>) => {
    const kept: number[] = []
    for (const i of indices) {
      const k = remap.get(i)
      if (k !== undefined) kept.push(k)
    }
    return kept
  }
  if (input.autoIndices) body.auto_indices = project(input.autoIndices)
  if (input.manualIndices?.size) body.manual_indices = project(input.manualIndices)
  if (input.pinnedIndices?.size) body.pinned_indices = project(input.pinnedIndices)
  return body
}

const isRecord = (v: unknown): v is Record<string, unknown> => typeof v === 'object' && v !== null && !Array.isArray(v)
const isNum = (v: unknown): v is number => typeof v === 'number' && Number.isFinite(v)
const isStrOrNull = (v: unknown): v is string | null => v === null || typeof v === 'string'

function parseTrack(raw: unknown): Track | null {
  if (!isRecord(raw)) return null
  if (typeof raw.ref !== 'string' || !raw.ref) return null
  if (typeof raw.title !== 'string' || typeof raw.artist !== 'string') return null
  if (!isNum(raw.duration_ms) || raw.duration_ms < 0) return null
  const artists = Array.isArray(raw.artists)
    ? raw.artists.flatMap((a) =>
        isRecord(a) && typeof a.ref === 'string' && typeof a.name === 'string'
          ? [{ ref: a.ref, name: a.name, avatar_url: typeof a.avatar_url === 'string' ? a.avatar_url : null }]
          : [],
      )
    : []
  const album =
    isRecord(raw.album) && typeof raw.album.ref === 'string' && typeof raw.album.title === 'string'
      ? { ref: raw.album.ref, title: raw.album.title }
      : null
  return sanitizeTrack({
    ref: raw.ref,
    title: raw.title,
    artist: raw.artist,
    artists,
    album,
    duration_ms: raw.duration_ms,
    cover_url: typeof raw.cover_url === 'string' ? raw.cover_url : null,
    url: null,
    explicit: raw.explicit === true,
    available: raw.available !== false,
    plays: isNum(raw.plays) ? raw.plays : undefined,
    why: isRecord(raw.why) ? (raw.why as unknown as Track['why']) : undefined,
  })
}

function validOrder(order: unknown, n: number): order is number[] {
  if (!Array.isArray(order) || order.length !== n) return false
  const seen = new Set<number>()
  for (const v of order) {
    if (!Number.isInteger(v) || v < 0 || v >= n || seen.has(v)) return false
    seen.add(v)
  }
  return true
}

/** Строка из хранилища → проверенное тело. Не тот формат, чужой аккаунт, выход за границы, битый JSON — null. */
export function parseSnapshot(raw: string | null | undefined, account: string): SnapshotBody | null {
  if (typeof raw !== 'string' || !raw) return null
  let data: unknown
  try {
    data = JSON.parse(raw)
  } catch {
    return null
  }
  if (!isRecord(data) || data.v !== SNAPSHOT_VERSION || data.account !== account) return null
  if (!isNum(data.seq) || !isNum(data.saved_at)) return null
  if (!Array.isArray(data.tracks) || !data.tracks.length) return null
  const tracks: Track[] = []
  for (const r of data.tracks) {
    const t = parseTrack(r)
    if (!t) return null
    tracks.push(t)
  }
  const { index, position_ms: positionMs } = data
  if (!Number.isInteger(index) || (index as number) < 0 || (index as number) >= tracks.length) return null
  const cur = tracks[index as number]
  if (!isNum(positionMs) || positionMs < 0 || (cur.duration_ms > 0 && positionMs > cur.duration_ms)) return null
  if (typeof data.shuffle !== 'boolean') return null
  if (data.repeat !== 'off' && data.repeat !== 'all' && data.repeat !== 'one') return null
  if (!isStrOrNull(data.context) || !isStrOrNull(data.context_title)) return null
  const order = data.shuffle_order
  if (order !== undefined && !validOrder(order, tracks.length)) return null
  const auto = data.auto
  if (auto !== undefined && (!Array.isArray(auto) || auto.some((r) => typeof r !== 'string'))) return null
  const body: SnapshotBody = {
    v: SNAPSHOT_VERSION,
    account,
    seq: data.seq,
    saved_at: data.saved_at,
    tracks,
    index: index as number,
    position_ms: positionMs,
    shuffle: data.shuffle,
    repeat: data.repeat,
    context: data.context as string | null,
    context_title: data.context_title as string | null,
  }
  const numbers = data.album_rows
  if (body.context?.startsWith('album:') && Array.isArray(numbers) && numbers.length === tracks.length &&
      numbers.every(n => Number.isSafeInteger(n) && n >= 0 && n <= 1_000_000)) {
    body.album_rows = numbers
    tracks.forEach((row,i) => { if (numbers[i]) tracks[i] = albumRow(row, body.context!, numbers[i]) })
  }
  if (data.playlist_entries !== undefined) {
    if (!validOrigins(data.playlist_entries, tracks)) return null
    body.playlist_entries = data.playlist_entries
  }
  if (order) body.shuffle_order = order as number[]
  if (auto) body.auto = auto as string[]
  // Закрепление независимо от происхождения. Ошибка необязательных меток
  // не должна лишить владельца всей очереди.
  const pins = data.pinned_indices
  if (Array.isArray(pins) && pins.length <= tracks.length && new Set(pins).size === pins.length &&
      pins.every(i => Number.isInteger(i) && i >= 0 && i < tracks.length)) body.pinned_indices = pins
  const marked = new Set<number>()
  for (const key of ['auto_indices', 'manual_indices'] as const) {
    const indices = data[key]
    if (indices === undefined) continue
    if (!Array.isArray(indices) || indices.length > tracks.length ||
        indices.some(i => !Number.isInteger(i) || i < 0 || i >= tracks.length) ||
        new Set(indices).size !== indices.length || indices.some(i => marked.has(i))) return null
    for (const i of indices) marked.add(i)
    body[key] = indices
  }
  return body
}

/** Порядок игры и позиция текущего в нём (`shuffle_order` нет — по порядку списка). */
export function orderOf(body: SnapshotBody): { order: number[]; pos: number } {
  const order = body.shuffle_order ? [...body.shuffle_order] : body.tracks.map((_, i) => i)
  return { order, pos: Math.max(0, order.indexOf(body.index)) }
}

export interface Picked {
  snapshot: SnapshotBody | null
  /** Восстановление уже падало дважды — снимки аккаунта чистим, стартуем без восстановления. */
  clear: boolean
}

/**
 * Какой снимок поднимать. Первая попытка — свежий (`cur`), он битый — предыдущий (`prev`); прошлая попытка не дошла
 * до конца (`attempts` 1) — предыдущий; второй сбой подряд — никакой и очистка.
 */
export function pickSnapshot(load: SnapshotLoad | null, account: string): Picked {
  if (!load) return { snapshot: null, clear: false }
  if (load.attempts >= MAX_RESTORE_ATTEMPTS) return { snapshot: null, clear: true }
  const prev = () => parseSnapshot(load.prev, account)
  if (load.attempts === 1) return { snapshot: prev(), clear: false }
  return { snapshot: parseSnapshot(load.cur, account) ?? prev(), clear: false }
}

/** Ближайшая доступная позиция: сама, потом вперёд, потом назад. Никого нет — null. Ничего не удаляет. */
export function nearestAvailable<T>(list: readonly T[], pos: number, isAvailable: (t: T) => boolean): number | null {
  if (pos >= 0 && pos < list.length && isAvailable(list[pos])) return pos
  for (let i = pos + 1; i < list.length; i++) if (isAvailable(list[i])) return i
  for (let i = Math.min(pos, list.length) - 1; i >= 0; i--) if (isAvailable(list[i])) return i
  return null
}

/** Номер записи: растёт всегда, даже если часы откатились, — хранилище отбрасывает запоздалые записи по нему. */
export const nextSeq = (last: number, now: number = Date.now()): number => Math.max(last + 1, now)

export interface WriterDeps {
  /** `false` — запоздалая запись, хранилище её отбросило. */
  save(account: string, seq: number, body: string): Promise<boolean>
  /** Только хранилища без нативного выхода. В SQLite очистка уже сделана под замком смены сессии. */
  clear?(account: string): Promise<void>
  /** Аккаунт, которому сейчас принадлежит очередь в памяти; null — очереди нет или аккаунт ещё не известен. */
  account(): string | null
  /** Тело снимка из текущего состояния плеера; null — писать нечего. */
  build(account: string, seq: number): SnapshotBody | null
  warn(message: string, error: unknown): void
}

/**
 * Последовательная запись снимков. Запросы схлопываются: пока запись ждёт очереди, новые не копятся, а тело собирается
 * уже в момент записи (самое свежее состояние). Смена аккаунта (`stop`) отбрасывает ожидающее, поздний ответ
 * не относится к новой очереди, даже если между этими двумя записями успели войти снова с тем же id.
 */
export class SnapshotWriter {
  private chain: Promise<void> = Promise.resolve()
  private queued = false
  private blocked = true
  private epoch = 0
  private seq = 0
  private failing = false
  /** Хранилище отвечало «запоздалая запись» (другой экземпляр записал позже) — без шума в журнале. */
  lateRejected = false

  constructor(private readonly deps: WriterDeps) {}

  /** Разрешить запись: `lastSeq` — `cur_seq` из `player_snapshot_load` этого аккаунта. */
  start(lastSeq: number | null) {
    this.failing = this.lateRejected = false
    this.seq = lastSeq ?? 0
    this.blocked = false
  }

  /** Попросить записать снимок (смена трека, перестановка, таймер, уход в фон). */
  schedule() {
    if (this.blocked || this.queued) return
    this.queued = true
    const epoch = this.epoch
    this.chain = this.chain.then(() => epoch === this.epoch ? this.write() : undefined)
  }

  /** Аккаунт сменился или вышел: запись закрыта до следующего `start`; вернёт, когда ушедшая запись разобрана. */
  stop(): Promise<void> {
    this.epoch++
    this.blocked = true
    this.queued = false
    return this.chain
  }

  /** Дождаться записей, поставленных в очередь (тесты, выгрузка). */
  idle(): Promise<void> {
    return this.chain
  }

  private async write() {
    this.queued = false
    if (this.blocked) return
    const epoch = this.epoch
    const account = this.deps.account()
    if (!account) return
    const seq = nextSeq(this.seq)
    const body = this.deps.build(account, seq)
    if (!body) return
    this.seq = seq
    try {
      const ok = await this.deps.save(account, seq, JSON.stringify(body))
      if (epoch !== this.epoch) {
        if (ok && this.blocked && this.deps.clear) {
          try { await this.deps.clear(account) }
          catch (e) { this.deps.warn('снимок прошлого аккаунта не стёрт', e) }
        }
        return
      }
      if (!ok) this.lateRejected = true
      this.failing = false
    } catch (e) {
      if (epoch !== this.epoch) return
      if (!this.failing) this.deps.warn('снимок очереди не записан', e)
      this.failing = true
    }
  }
}

/** Старый путь восстановления (`player_state` + `queue_extra`) — одноразовая миграция: только пока флаг не поставлен
 *  и у аккаунта снимков ещё не было вообще (`existed`). Дальше новому аккаунту чужая очередь из него не достанется. */
export const useLegacyRestore = (load: SnapshotLoad | null, legacyDone: boolean): boolean =>
  !legacyDone && !load?.existed

export const LOCAL_ACCOUNT = 'local'

/** Чей аккаунт у снимков: id пользователя; без входа — 'local'. Вошли, а пользователя (`/me`) ещё нет — null: аккаунт
 *  не определён, очередь не восстанавливаем и не пишем, пока он не появится. Пока статус не пришёл — тоже null. */
export function accountKeyOf(s: { user: { id: string } | null; signedIn: boolean; checked: boolean }): string | null {
  if (s.user) return s.user.id
  if (!s.checked || s.signedIn) return null
  return LOCAL_ACCOUNT
}

/** Что делать с очередью в памяти, когда ключ аккаунта изменился (правило одинаково на всех платформах):
 *  `none` — ничего (не определён или тот же); `adopt` — раньше ключа не было, аккаунт занимает очередь;
 *  `keep` — `local → пользователь`: очередь остаётся, музыка не прерывается, дальше пишем под новым id;
 *  `reset` — другой пользователь или выход: стоп и очередь прочь. */
export type AccountChange = 'none' | 'adopt' | 'keep' | 'reset'
export function accountChange(prev: string | null, next: string | null): AccountChange {
  if (next === null || prev === next) return 'none'
  if (prev === null) return 'adopt'
  return prev === LOCAL_ACCOUNT ? 'keep' : 'reset'
}

export interface PlayableQueue {
  tracks: Track[]
  order: number[]
  pos: number
  /** Текущим стал другой трек (прежний недоступен) — позицию внутри него переносить нельзя. */
  moved: boolean
}

/**
 * Очередь для восстановления. Текущий недоступен — ближайший доступный (сам, вперёд, назад). В сети ничего не
 * удаляем; в офлайне (`offline`) из очереди уходят недоступные треки, индексы и порядок пересчитываются.
 * Некого играть в офлайне — null; в сети остаёмся на прежнем месте.
 */
export function restorableQueue(
  tracks: readonly Track[],
  order: readonly number[],
  pos: number,
  offline: boolean,
  isAvailable: (t: Track) => boolean,
): PlayableQueue | null {
  if (!Number.isInteger(pos) || pos < 0 || pos >= order.length ||
      order.some(i => !Number.isInteger(i) || i < 0 || i >= tracks.length)) return null
  // Индекс файлов может обновиться между выбором трека и фильтрацией очереди.
  const local = offline ? tracks.map(t => isAvailable(t)) : null
  const at = nearestAvailable(order, pos, i => local ? local[i] : isAvailable(tracks[i]))
  if (at === null && offline) return null
  const target = at ?? pos
  if (!local) return { tracks: [...tracks], order: [...order], pos: target, moved: target !== pos }
  const remap = new Map<number, number>()
  const kept: Track[] = []
  tracks.forEach((t, i) => {
    if (!local[i]) return
    remap.set(i, kept.length)
    kept.push(t)
  })
  const newOrder = order.filter((i) => remap.has(i)).map((i) => remap.get(i)!)
  return { tracks: kept, order: newOrder, pos: newOrder.indexOf(remap.get(order[target])!), moved: target !== pos }
}
