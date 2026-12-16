// Журнал переходов сведения (docs/BLEND_DIAG.md): ID перехода, формат строки и снимок дека. Формат один на ПК,
// iPhone и Android — менять в трёх местах. Строки идут в журнал сессии уровнем INFO (crashlog.rs), не считаются
// ошибкой и не попадают в лимит errors.ts. Токенов и ссылок на поток здесь нет — только ref трека.

import { api } from '../../lib/api'

/** Снимок одного дека для строки журнала; `null` в поле — данных нет, пишем «нет». */
export interface DeckSnap {
  title: string | null
  artist: string | null
  ref: string | null
  /** Сервис резерва, если трек играет не со своего. */
  via: string | null
  bpm: number | null
  pos: number | null
  dur: number | null
  rate: number | null
  preserves: boolean | null
  vol: number | null
  state: string
}

/** Общая часть строки события. */
export interface TraceHead {
  id: string
  sinceMs: number
  opMs: number
  activeFrom: 'A' | 'B'
  activeTo: 'A' | 'B'
  decks: number
}

const SOURCES: Record<string, string> = {
  sc: 'SoundCloud',
  ym: 'Yandex Music',
  sp: 'Spotify',
  yt: 'YouTube Music',
  vk: 'VK',
  local: 'local',
}

let counter = 0

/** `t<счётчик процесса>-<4 hex>`: один на все события перехода. */
export function newTraceId(): string {
  counter++
  const tail = Math.floor(Math.random() * 0x10000)
    .toString(16)
    .padStart(4, '0')
  return `t${counter}-${tail}`
}

/** Название сервиса по префиксу ref (`sc:123` → SoundCloud); неизвестный префикс — как есть. */
export function sourceOf(ref: string | null): string {
  if (!ref) return 'нет'
  const prefix = ref.split(':', 1)[0]
  return SOURCES[prefix] ?? prefix
}

const num = (x: number | null, digits: number) => (x !== null && Number.isFinite(x) ? x.toFixed(digits) : null)

/** Название и исполнитель без переводов строк и кавычек, чтобы строка журнала осталась одной строкой. */
const clean = (s: string) => s.replace(/[\r\n"]+/g, ' ').replace(/ {2,}/g, ' ').trim()

/** `"Название" — Исполнитель [SoundCloud sc:123] bpm=128.0 pos=61.20/184.00 rate=1.067 vol=0.84 state=playing`. */
export function formatDeck(s: DeckSnap | null): string {
  if (!s) return 'state=none'
  const title = s.title ? `"${clean(s.title)}"` : 'title=нет'
  const artist = s.artist ? ` — ${clean(s.artist)}` : ''
  const via = s.via ? ` via ${SOURCES[s.via] ?? s.via}` : ''
  const src = s.ref ? ` [${sourceOf(s.ref)} ${s.ref}${via}]` : ''
  const pos = num(s.pos, 2)
  const dur = num(s.dur, 2)
  const posText = pos === null ? 'pos=нет' : `pos=${pos}/${dur ?? 'нет'}`
  const parts = [
    `${title}${artist}${src}`,
    `bpm=${num(s.bpm, 1) ?? 'нет'}`,
    posText,
    `rate=${num(s.rate, 3) ?? 'нет'}`,
    ...(s.preserves === null ? [] : [`pitch=${s.preserves ? 'keep' : 'follow'}`]),
    `vol=${num(s.vol, 2) ?? 'нет'}`,
    `state=${s.state}`,
  ]
  return parts.join(' ')
}

/** Целая строка события без префикса `BLEND`. */
export function formatEvent(name: string, h: TraceHead, a: DeckSnap | null, b: DeckSnap | null, extra: string): string {
  const head = `${name} id=${h.id} +${Math.round(h.sinceMs)} op=${Math.round(h.opMs)} active=${h.activeFrom}→${h.activeTo} decks=${h.decks}`
  return `BLEND ${head} | A: ${formatDeck(a)} | B: ${formatDeck(b)}${extra ? ` | ${extra}` : ''}`
}

/** Не чаще ~10 строк в секунду: ведро на 12 строк, пополнение 10 в секунду. Прогресс и стоп-кадры при почти пустом
 *  ведре отбрасываем первыми — события передачи дека важнее. */
const BUCKET = 12
const REFILL_PER_SEC = 10
const LOW_WATER = 6
let tokens = BUCKET
let refilledAt = 0

/** Сбросить ведро (тесты). */
export function resetTraceLimiter() {
  tokens = BUCKET
  refilledAt = 0
}

/** Можно ли писать строку сейчас; `droppable` — строка из часто повторяемых (прогресс, стоп-кадры). */
export function allowTrace(nowMs: number, droppable: boolean): boolean {
  if (refilledAt === 0) refilledAt = nowMs
  tokens = Math.min(BUCKET, tokens + ((nowMs - refilledAt) / 1000) * REFILL_PER_SEC)
  refilledAt = nowMs
  if (droppable ? tokens < LOW_WATER : tokens < 1) return false
  tokens -= 1
  return true
}

/** Строка в журнал сессии: уровень info, не через `errors.ts` (у того лимит 60 на ошибки). */
export function writeTrace(line: string, droppable = false) {
  if (!allowTrace(Date.now(), droppable)) return
  void api.logFrontend('info', line).catch(() => {})
}
