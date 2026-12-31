// Импорт плейлиста по ссылке (NEXT_PROMPT этап 5) — чистая логика экрана: события прогресса
// `import:progress` (src-tauri/src/import_link.rs) складываются в состояние без мутаций, из него —
// сводка «Нашлось N из M», ненайденные и треки нового плейлиста. Подбор пар — в Rust
// (services/import.rs, той же сверкой, что и резервный сервис).
import type { Track } from './api'
import type { ServiceId } from './services'
import { servicesQuery } from './local'

/** Apple Music: своего сервиса в Sonar нет — только источник импорта (значок, подпись). */
export const APPLE_MUSIC = 'am'
/** Сервис источника импорта: сервис реестра или Apple Music. */
export type ImportService = ServiceId | typeof APPLE_MUSIC | 'deezer'

/** Откуда переносим (`ImportHead` в services/import.rs). */
export interface ImportHead {
  service: ImportService
  album: boolean
  title: string
  owner: string
  cover_url: string | null
  /** Известный размер источника, не меньше количества прочитанных строк. */
  total: number
  partial?: boolean
  /** ref плейлиста/альбома сервиса или адрес страницы Apple Music. */
  source: string
}

/** Ссылка на плейлист или альбом — её можно переносить (экран переноса). Остальное (трек, артист, неясное) —
 *  в Поиск: там карточка ссылки (`SearchLink`) сама разберётся. Разбор — как `parse` в providers/links.rs;
 *  сомнительное считаем НЕ набором. */
export function isCollectionLink(link: string): boolean {
  const s = link.trim()
  if (!s) return false
  if (s.startsWith('spotify:')) return /^spotify:(playlist|album):/.test(s)
  let url: URL
  try {
    url = new URL(/^https?:\/\//.test(s) ? s : `https://${s}`)
  } catch {
    return false
  }
  const host = url.hostname.replace(/^(www|m)\./, '')
  const parts = url.pathname.split('/').filter(Boolean)
  // как `apple()` в providers/links.rs: /<страна>/playlist|album/<имя>/<id>; артист и библиотека — не набор
  if (host === 'music.apple.com') return !(parts[1] === 'album' && url.searchParams.has('i')) && (parts[1] === 'playlist' || parts[1] === 'album') && !!parts[3]
  if (host.endsWith('soundcloud.com')) return parts.indexOf('sets') >= 1 && parts.indexOf('sets') < parts.length - 1
  if (host.startsWith('music.yandex.')) {
    if (parts[0] === 'album') return !parts.includes('track')
    return parts[0] === 'users' && parts[2] === 'playlists'
  }
  if (host === 'open.spotify.com' || host === 'play.spotify.com') {
    const p = parts[0]?.startsWith('intl-') ? parts.slice(1) : parts
    return p[0] === 'playlist' || p[0] === 'album' || (p[0] === 'collection' && p[1] === 'tracks')
  }
  if (host === 'youtube.com' || host === 'music.youtube.com') {
    const list = url.searchParams.get('list')
    if (parts[0] === 'playlist') return !!list
    // трек из плейлиста (`watch?v=…&list=PL…`) — ссылка на плейлист; микс `RD…` — просто трек
    if (parts[0] === 'watch') return !!list && !list.startsWith('RD')
    return parts[0] === 'browse' && (parts[1]?.startsWith('MPREb_') || parts[1]?.startsWith('VL') || false)
  }
  return false
}

/** kept — трек сервиса, который сам играет; found — нашлась пара; missing — пары нет. */
export type StepStatus = 'kept' | 'found' | 'missing'

export interface ImportStep {
  index: number
  status: StepStatus
  /** Что попадёт в плейлист: сам трек или найденная пара. */
  track: Track | null
}

export interface ImportResult {
  head: ImportHead
  tracks: Track[]
  steps: ImportStep[]
}

/** Событие `import:progress`: сначала шапка и треки, потом шаг на каждый трек (в любом порядке). */
export type ImportProgress =
  | { kind: 'head'; job: string; head: ImportHead; tracks: Track[] }
  | { kind: 'step'; job: string; step: ImportStep }

export interface ImportState {
  head: ImportHead | null
  /** Треки источника по порядку. */
  tracks: readonly Track[]
  /** Шаг на трек того же номера; `null` — ещё ищется. */
  steps: readonly (ImportStep | null)[]
  /** Только решения пользователя, по вхождению. Исходный результат не затирается. */
  manual?: Readonly<Record<number, Track>>
}

export const EMPTY_IMPORT: ImportState = Object.freeze({ head: null, tracks: [], steps: [] })

/** Новое состояние после события (прежнее не меняется). */
export function applyProgress(state: ImportState, ev: ImportProgress): ImportState {
  if (ev.kind === 'head') return { head: ev.head, tracks: ev.tracks, steps: ev.tracks.map(() => null) }
  const { index } = ev.step
  if (index < 0 || index >= state.steps.length) return state
  return { ...state, steps: state.steps.map((s, i) => (i === index ? ev.step : s)) }
}

/** Итог команды `import_link` — окончательное состояние (события могли не дойти). */
export function fromResult(r: ImportResult): ImportState {
  const steps: (ImportStep | null)[] = r.tracks.map(() => null)
  for (const step of r.steps) {
    if (Number.isInteger(step.index) && step.index >= 0 && step.index < steps.length) steps[step.index] = step
  }
  return { head: r.head, tracks: r.tracks, steps }
}

export interface ImportSummary {
  /** Сколько треков уже проверено. */
  checked: number
  /** Нашлось: свои треки играющих сервисов + найденные пары. */
  matched: number
  /** Сколько треков прочитано из источника. */
  total: number
  /** Номера ненайденных треков по порядку. */
  missing: number[]
  done: boolean
}

export function importStep(state: ImportState, index: number): ImportStep | null {
  const track = state.manual?.[index]
  return track ? { index, status: 'found', track } : state.steps[index] ?? null
}

export function importSummary(state: ImportState): ImportSummary {
  const missing: number[] = []
  let checked = 0
  for (let index = 0; index < state.steps.length; index++) {
    const step = importStep(state, index)
    if (!step) continue
    checked++
    if (step.status === 'missing') missing.push(index)
  }
  const total = state.tracks.length
  return { checked, matched: checked - missing.length, total, missing, done: !!state.head && checked === total }
}

/** Один порядок для предпросмотра, CSV и записи. У повторов показываем номер первой строки. */
export function importSelection(state: ImportState, keepRepeats = false) {
  const seen = new Map<string, number>()
  const repeats = new Map<number, number>()
  const ambiguous = new Set<number>()
  const indices: number[] = []
  const tracks: Track[] = []
  for (let i = 0; i < state.steps.length; i++) {
    const track = importStep(state, i)?.track
    if (!track) continue
    const earlier = seen.get(track.ref)
    if (earlier !== undefined) {
      repeats.set(i, earlier)
      if (state.tracks[i]?.ref !== state.tracks[earlier]?.ref) {
        ambiguous.add(i)
        continue
      }
      if (!keepRepeats) continue
    } else seen.set(track.ref, i)
    tracks.push(track)
    indices.push(i)
  }
  return { tracks, repeats, ambiguous, indices }
}

export function importTracks(state: ImportState): Track[] {
  return importSelection(state).tracks
}

/** Белый список кодов. Даже неизвестный ответ провайдера не может попасть в файл как текст. */
export function importReport(state: ImportState) {
  const { repeats } = importSelection(state)
  const rows = ['row,automatic,manual,repeat_of']
  for (let i = 0; i < state.tracks.length; i++) {
    const status = state.steps[i]?.status
    const code = status === 'found' || status === 'kept' || status === 'missing' ? status : 'unchecked'
    const first = repeats.get(i)
    rows.push(`${i+1},${code},${state.manual?.[i] ? 1 : 0},${first === undefined ? '' : first+1}`)
  }
  return rows.join('\r\n') + '\r\n'
}

export const IMPORT_PAGE = 50
export function importPage(total: number, offset: number) {
  const last = Math.max(0, Math.floor((total-1)/IMPORT_PAGE) * IMPORT_PAGE)
  const start = Math.min(last, Math.max(0, Math.floor(offset/IMPORT_PAGE) * IMPORT_PAGE))
  return { start, end: Math.min(start+IMPORT_PAGE,total), total }
}

/** Сколько строк из заявленного источником числа не прочиталось. Ноль не гарантирует полноты. */
export function unreadCount(state: ImportState): number {
  return state.head ? Math.max(0, state.head.total - state.tracks.length) : 0
}

/** Запрос «Искать вручную»: «исполнитель название», как у пропавшего локального файла. */
export function manualQuery(track: Pick<Track, 'title' | 'artist'>): string {
  return servicesQuery(track)
}

// Непрочитанные строки входят в размер источника, но не в число проверенных.
export function progressShare(s: ImportSummary, unread = 0): number {
  const size = s.total + unread
  return size ? s.checked / size : s.done ? 1 : 0
}

let seq = 0
/** id задачи импорта: по нему фильтруются события и работает отмена. */
export function newJobId(now = Date.now()): string {
  seq += 1
  return `imp-${now.toString(36)}-${seq}`
}
