// Суточная обезличенная сводка Sonar Mix и сведения (RELEASE_1.0 §Д, `POST /api/telemetry/daily`, docs/API.md
// «Данные для обучения»). Здесь — чистая логика: накопитель по дням, исход трека, ограничения контракта, сборка тела,
// выбор дней для отправки. Хранение и сеть — `telemetry.svelte.ts`.
//
// В накопителе и теле нет ни названий, ни id и ссылок треков, ни логина: только режим Mix, исход, темп, тон,
// жанр-метка (если есть), сервис-источник и параметры перехода.
//
// Менять в обоих местах: iPhone — ios/Sonar/Core/Telemetry/DailySummary.swift,
// Android — android/app/src/main/java/com/folzy/sonar/core/telemetry/DailySummary.kt
import { currentDesktop } from './desktop-platform'
import { camelotName } from '../player/blend/camelot'
import { sessionEnded } from './account-ban'
import { serviceOf } from './services'

/** Версия схемы сводки (поле `v`). */
export const SCHEMA_V = 1
/** Ограничения контракта: треков Mix, переходов, режимов Mix в одной сводке. */
export const MAX_TRACKS = 500
export const MAX_BLEND = 300
export const MAX_MODES = 16
/** Сколько дней копим и пробуем слать; дальше сервер не берёт (`day` не старше 7 дней). */
export const KEEP_DAYS = 7
/** Слать дни не старше этого: сервер считает возраст по UTC, и в сутках на границе локальная дата уже может не пройти. */
export const SEND_DAYS = 6
/** Пропуск раньше этого — «пропущен до 30 с», позже — `partial`. */
export const EARLY_MS = 30_000
/** Доля трека, с которой он «дослушан» (авто-смена без пропуска — с `FINISH_AUTO`: сведение режет конец раньше). */
export const FINISH_RATIO = 0.9
export const FINISH_AUTO = 0.8
/** Трек без известной длины считается дослушанным с этого времени. */
const FINISH_UNKNOWN_MS = 150_000

export type Outcome = 'skip' | 'finish' | 'partial'
export type Source = 'sc' | 'ym' | 'yt' | 'sp' | 'local' | 'other'

export interface ModeCount {
  served: number
  skipped: number
  finished: number
}

export interface TrackEntry {
  mode: string
  outcome: Outcome
  bpm: number | null
  key: string | null
  genre: string | null
  source: Source
}

export interface BlendEntry {
  kind: string
  len_s: number
  beatmatch: boolean
  bpm_a: number | null
  bpm_b: number | null
  key_a: string | null
  key_b: string | null
  pitch_shift: number
  rating: 1 | -1 | null
  fallback: boolean
}

export interface DaySummary {
  modes: Record<string, ModeCount>
  tracks: TrackEntry[]
  blend: BlendEntry[]
}

/** Накопитель: локальная дата `YYYY-MM-DD` → сводка за этот день. */
export type DayStore = Record<string, DaySummary>

export interface SummaryBody {
  v: typeof SCHEMA_V
  platform: 'windows' | 'macos'
  app_version: string
  day: string
  mix?: { modes: Record<string, ModeCount>; tracks: TrackEntry[] }
  blend?: BlendEntry[]
}

// ——— очистка значений под контракт ———

const MODE_RE = /^[a-z0-9_-]{1,32}$/
const KEY_RE = /^(?:[1-9]|1[0-2])[AB]$/
const DAY_RE = /^\d{4}-\d{2}-\d{2}$/
const SOURCES: readonly Source[] = ['sc', 'ym', 'yt', 'sp', 'local', 'other']
const OUTCOMES: readonly Outcome[] = ['skip', 'finish', 'partial']

const round = (x: number, digits: number) => Math.round(x * 10 ** digits) / 10 ** digits
const clamp = (x: number, lo: number, hi: number) => Math.min(hi, Math.max(lo, x))
const isNum = (x: unknown): x is number => typeof x === 'number' && Number.isFinite(x)
const isObj = (x: unknown): x is Record<string, unknown> => typeof x === 'object' && x !== null && !Array.isArray(x)

/** Режим Mix / вид перехода → `[a-z0-9_-]`, до 32 знаков. */
export function cleanId(raw: string): string {
  const s = raw.toLowerCase().replace(/[^a-z0-9_-]/g, '_').slice(0, 32)
  return s || 'other'
}

/** Темп: неизвестный или вне 0…400 — `null`, а не 0 (сервер 0 не принимает как «неизвестно»). */
export function bpmOrNull(x: unknown): number | null {
  if (!isNum(x)) return null
  const r = round(x, 1)
  return r > 0 && r <= 400 ? r : null
}

/** Тональность анализа сведения (0…23, `key.ts`) → Camelot `8A`; не знаем — `null`. */
export function keyName(k: unknown): string | null {
  if (!isNum(k) || !Number.isInteger(k) || k < 0 || k > 23) return null
  return camelotName(k)
}

/** Жанр-метка: нижний регистр, до 32 знаков; пусто — `null`. */
export function genreOrNull(x: unknown): string | null {
  if (typeof x !== 'string') return null
  const s = x.trim().toLowerCase().slice(0, 32).trim()
  return s || null
}

/** Сервис трека по префиксу ref; VK и незнакомое — `other`. */
export function sourceOf(ref: string | null | undefined): Source {
  const id = serviceOf(ref)
  return id === 'sc' || id === 'ym' || id === 'yt' || id === 'sp' || id === 'local' ? id : 'other'
}

// ——— исход трека ———

export interface OutcomeInput {
  listenedMs: number
  /** 0 или меньше — длина неизвестна. */
  durationMs: number
  /** Пропущен вручную (кнопка, клавиша, переход по очереди). */
  skipped: boolean
}

/**
 * `finish` — дослушан: ≥ 90 % длины (без длины — ≥ 150 с); сменился сам, без пропуска, — с 80 % (сведение и
 * кроссфейд режут конец раньше). Иначе skip — только ручной пропуск до 30 с, остальные исходы — partial.
 */
export function outcomeOf(o: OutcomeInput): Outcome {
  const listened = Math.max(0, o.listenedMs)
  if (o.durationMs > 0) {
    const f = listened / o.durationMs
    if (f >= FINISH_RATIO || (!o.skipped && f >= FINISH_AUTO)) return 'finish'
  } else if (listened >= FINISH_UNKNOWN_MS) {
    return 'finish'
  }
  return o.skipped && listened < EARLY_MS ? 'skip' : 'partial'
}

// ——— накопитель ———

const emptyDay = (): DaySummary => ({ modes: {}, tracks: [], blend: [] })

/** Локальная дата `YYYY-MM-DD`. */
export function dayKey(d: Date): string {
  const p = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}`
}

/** Сколько суток от `day` до `today` (0 — сегодня, 1 — вчера). Кривая дата — `NaN`. */
export function ageDays(day: string, today: string): number {
  if (!DAY_RE.test(day) || !DAY_RE.test(today)) return NaN
  const ms = (s: string) => {
    const [y, m, d] = s.split('-').map(Number)
    return Date.UTC(y, m - 1, d)
  }
  return Math.round((ms(today) - ms(day)) / 86_400_000)
}

function daySummary(store: DayStore, day: string): DaySummary {
  return (store[day] ??= emptyDay())
}

/** Счётчик режима; новый режим сверх 16 не заводится (`null`). */
function modeCount(s: DaySummary, mode: string): ModeCount | null {
  const existing = s.modes[mode]
  if (existing) return existing
  if (Object.keys(s.modes).length >= MAX_MODES) return null
  return (s.modes[mode] = { served: 0, skipped: 0, finished: 0 })
}

/** Трек выдан в Sonar Mix (`n` < 0 — выдача отменена: трек так и не прозвучал). */
export function recordServed(store: DayStore, day: string, mode: string, n = 1): void {
  const c = modeCount(daySummary(store, day), cleanId(mode))
  if (c) c.served = Math.max(0, c.served + n)
}

export interface TrackInput extends OutcomeInput {
  mode: string
  ref: string
  bpm: number | null
  /** Тональность анализа (0…23) или `null`. */
  key: number | null
  genre?: string | null
}

/** Исход трека Mix: счётчик режима и запись о треке (до 500 в день; сверх — только счётчик). */
export function recordTrackEnd(store: DayStore, day: string, i: TrackInput): TrackEntry | null {
  const s = daySummary(store, day)
  const mode = cleanId(i.mode)
  const c = modeCount(s, mode)
  if (!c) return null
  const outcome = outcomeOf(i)
  if (outcome === 'skip') c.skipped++
  else if (outcome === 'finish') c.finished++
  if (s.tracks.length >= MAX_TRACKS) return null
  const entry: TrackEntry = {
    mode,
    outcome,
    bpm: bpmOrNull(i.bpm),
    key: keyName(i.key),
    genre: genreOrNull(i.genre),
    source: sourceOf(i.ref),
  }
  s.tracks.push(entry)
  return entry
}

export interface BlendInput {
  kind: string
  lenSec: number
  beatmatch: boolean
  bpmA: number | null
  bpmB: number | null
  keyA: number | null
  keyB: number | null
  /** Сдвиг тона B, полутонов. */
  shift: number
  /** Был ли сброс в кроссфейд. */
  fallback: boolean
}

/** Что контроллер сведения знает о переходе (`BlendController.done` / `onFallback`). */
export type TransitionStat = Omit<BlendInput, 'fallback'>

export function blendEntry(i: BlendInput): BlendEntry {
  return {
    kind: cleanId(i.kind),
    len_s: round(clamp(isNum(i.lenSec) ? i.lenSec : 0, 0, 120), 1),
    beatmatch: i.beatmatch === true,
    bpm_a: bpmOrNull(i.bpmA),
    bpm_b: bpmOrNull(i.bpmB),
    key_a: keyName(i.keyA),
    key_b: keyName(i.keyB),
    pitch_shift: round(clamp(isNum(i.shift) ? i.shift : 0, -12, 12), 2),
    rating: null,
    fallback: i.fallback === true,
  }
}

/** Переход — в день (до 300); сверх — не пишется (`null`). Вернувшуюся запись потом дополняет {@link rateBlend}. */
export function recordBlend(store: DayStore, day: string, i: BlendInput): BlendEntry | null {
  const s = daySummary(store, day)
  if (s.blend.length >= MAX_BLEND) return null
  const entry = blendEntry(i)
  s.blend.push(entry)
  return entry
}

/** Оценка 👍/👎 в окне 60 с — в запись перехода. `false` — записи уже нет в накопителе (стёрта или день ушёл). */
export function rateBlend(store: DayStore, day: string, entry: BlendEntry, score: 1 | -1): boolean {
  if (!store[day]?.blend.includes(entry)) return false
  entry.rating = score
  return true
}

export function isEmptyDay(s: DaySummary | undefined): boolean {
  if (!s) return true
  return !s.tracks.length && !s.blend.length && Object.values(s.modes).every((c) => !c.served && !c.skipped && !c.finished)
}

// ——— разбор сохранённого ———

function cleanCount(x: unknown): number {
  return isNum(x) ? Math.max(0, Math.floor(x)) : 0
}

function cleanTrack(x: unknown): TrackEntry | null {
  if (!isObj(x) || typeof x.mode !== 'string' || !MODE_RE.test(x.mode)) return null
  if (!OUTCOMES.includes(x.outcome as Outcome)) return null
  return {
    mode: x.mode,
    outcome: x.outcome as Outcome,
    bpm: bpmOrNull(x.bpm),
    key: typeof x.key === 'string' && KEY_RE.test(x.key) ? x.key : null,
    genre: genreOrNull(x.genre),
    source: SOURCES.includes(x.source as Source) ? (x.source as Source) : 'other',
  }
}

function cleanBlend(x: unknown): BlendEntry | null {
  if (!isObj(x) || typeof x.kind !== 'string' || !MODE_RE.test(x.kind)) return null
  return {
    kind: x.kind,
    len_s: round(clamp(isNum(x.len_s) ? x.len_s : 0, 0, 120), 1),
    beatmatch: x.beatmatch === true,
    bpm_a: bpmOrNull(x.bpm_a),
    bpm_b: bpmOrNull(x.bpm_b),
    key_a: typeof x.key_a === 'string' && KEY_RE.test(x.key_a) ? x.key_a : null,
    key_b: typeof x.key_b === 'string' && KEY_RE.test(x.key_b) ? x.key_b : null,
    pitch_shift: round(clamp(isNum(x.pitch_shift) ? x.pitch_shift : 0, -12, 12), 2),
    rating: x.rating === 1 || x.rating === -1 ? x.rating : null,
    fallback: x.fallback === true,
  }
}

function cleanDay(x: unknown): DaySummary {
  const out = emptyDay()
  if (!isObj(x)) return out
  if (isObj(x.modes)) {
    for (const [k, v] of Object.entries(x.modes)) {
      if (!MODE_RE.test(k) || !isObj(v) || Object.keys(out.modes).length >= MAX_MODES) continue
      out.modes[k] = { served: cleanCount(v.served), skipped: cleanCount(v.skipped), finished: cleanCount(v.finished) }
    }
  }
  if (Array.isArray(x.tracks)) {
    for (const e of x.tracks) {
      const t = cleanTrack(e)
      if (t && out.tracks.length < MAX_TRACKS) out.tracks.push(t)
    }
  }
  if (Array.isArray(x.blend)) {
    for (const e of x.blend) {
      const b = cleanBlend(e)
      if (b && out.blend.length < MAX_BLEND) out.blend.push(b)
    }
  }
  return out
}

/** Сохранённая строка → накопитель; мусор и дни вне формата отбрасываются, остальное чистится до контракта. */
export function parseStore(raw: unknown): DayStore {
  if (typeof raw !== 'string' || !raw.trim()) return {}
  let v: unknown
  try {
    v = JSON.parse(raw)
  } catch {
    return {}
  }
  if (!isObj(v)) return {}
  const store: DayStore = {}
  for (const [day, s] of Object.entries(v)) {
    if (DAY_RE.test(day)) store[day] = cleanDay(s)
  }
  return store
}

/** Стереть дни старше {@link KEEP_DAYS}: сервер их не возьмёт. Возвращает, менялось ли что-то. */
export function pruneStore(store: DayStore, today: string): boolean {
  let changed = false
  for (const day of Object.keys(store)) {
    const age = ageDays(day, today)
    if (Number.isNaN(age) || age > KEEP_DAYS) {
      delete store[day]
      changed = true
    }
  }
  return changed
}

/** Какие дни слать: завершённые (вчера и раньше, до 6 суток назад) с непустой сводкой, старые сначала. */
export function daysToSend(store: DayStore, today: string): string[] {
  return Object.keys(store)
    .filter((day) => {
      const age = ageDays(day, today)
      return age >= 1 && age <= SEND_DAYS && !isEmptyDay(store[day])
    })
    .sort()
}

/** Тело запроса за день; пустая сводка — `null` (сервер её не пишет, слать незачем). */
export function buildBody(day: string, s: DaySummary, appVersion: string): SummaryBody | null {
  if (isEmptyDay(s) || !DAY_RE.test(day)) return null
  const modes: Record<string, ModeCount> = {}
  for (const [k, c] of Object.entries(s.modes).slice(0, MAX_MODES)) modes[k] = { served: c.served, skipped: c.skipped, finished: c.finished }
  const tracks = s.tracks.slice(0, MAX_TRACKS).map((t) => ({ ...t }))
  const blend = s.blend.slice(0, MAX_BLEND).map((b) => ({ ...b }))
  const body: SummaryBody = { v: SCHEMA_V, platform: currentDesktop, app_version: appVersion.slice(0, 32) || '0', day }
  if (Object.keys(modes).length || tracks.length) body.mix = { modes, tracks }
  if (blend.length) body.blend = blend
  return body
}

/**
 * Что делать с днём после попытки отправки. `null` — ответ пришёл (2xx; 400/413/422 мост считает за «выбросить»):
 * день стереть. Сессия кончилась (`signed_out`, бан) — не слать совсем. Сеть, 5xx, 429 — оставить на потом.
 */
export type Verdict = 'erase' | 'keep' | 'stop'
export function verdictOf(error: unknown | null): Verdict {
  if (error === null) return 'erase'
  return sessionEnded(error) ? 'stop' : 'keep'
}

/**
 * Отправить завершённые дни по одному, старые сначала (`send` бросает, если сервер не принял). Принятый или
 * выброшенный день стирается; на первой же ошибке (нет сети, 5xx, 429, сессии нет) — остановка, дни остаются на потом.
 * Пустые прошедшие дни и дни старше недели стираются без отправки. `true` — накопитель изменился.
 */
export async function flushStore(store: DayStore, today: string, appVersion: string, send: (body: SummaryBody) => Promise<void>): Promise<boolean> {
  let changed = pruneStore(store, today)
  for (const day of Object.keys(store)) {
    if (ageDays(day, today) >= 1 && isEmptyDay(store[day])) {
      delete store[day]
      changed = true
    }
  }
  for (const day of daysToSend(store, today)) {
    const body = buildBody(day, store[day], appVersion)
    if (body) {
      let err: unknown | null = null
      try {
        await send(body)
      } catch (e) {
        err = e ?? 'error'
      }
      if (verdictOf(err) !== 'erase') break
    }
    delete store[day]
    changed = true
  }
  return changed
}
