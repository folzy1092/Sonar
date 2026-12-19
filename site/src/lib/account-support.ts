// Вкладка «Поддержка» кабинета (docs/WEB_ACCOUNT.md Э6): чистая логика без DOM и сети — разбор ответов
// `/api/web/support/*`, подписи статуса и размера, проверка формы и файлов, код журнала `SN-XXXXX`, хэш `#support/<id>`.
// Живая часть — scripts/account-support.ts и account-support-upload.ts. Ответам сервера не доверяем: кривая строка
// выбрасывается, страница не падает.
import type { Lang } from '../i18n'
import { errorCode } from './account'

export type TicketKind = 'support' | 'bug' | 'idea'
export type TicketTopic = 'error' | 'payment' | 'account' | 'question'
export type TicketPlatform = 'windows' | 'ios' | 'android' | 'web'
export type TicketStatus = 'waiting' | 'answered' | 'closed'
/** Чипы-фильтры списка (на клиенте, по загруженным обращениям). */
export type TicketFilter = 'all' | 'waiting' | 'answered' | 'closed'

export const TOPICS: readonly TicketTopic[] = ['error', 'payment', 'account', 'question']
export const PLATFORMS: readonly TicketPlatform[] = ['windows', 'ios', 'android', 'web']
export const STATUSES: readonly TicketStatus[] = ['waiting', 'answered', 'closed']
export const FILTERS: readonly TicketFilter[] = ['all', 'waiting', 'answered', 'closed']

export const MAX_TEXT = 4000
export const MAX_FILES = 5
export const MAX_FILE_BYTES = 100 * 1024 * 1024
/** Сколько обращений просить за раз. */
export const PAGE_SIZE = 20

export interface SupportFile {
  readonly id: string
  readonly name: string
  readonly size: number
  readonly mime: string
}

export interface Ticket {
  readonly id: string
  readonly kind: TicketKind
  readonly topic: TicketTopic | null
  readonly platform: TicketPlatform | null
  readonly status: TicketStatus
  /** Мс. */
  readonly createdAt: number
  readonly updatedAt: number
  readonly preview: string
  readonly lastMessageId?: number
}

export interface TicketMessage {
  readonly id?: number
  readonly author: 'user' | 'admin'
  readonly text: string
  readonly createdAt: number
  readonly files: readonly SupportFile[]
  /** Вложение ушло в Telegram и на сайте файла нет. */
  readonly telegramAttachment: boolean
}

export interface TicketDetail extends Ticket {
  readonly messages: readonly TicketMessage[]
  readonly nextBefore: string | null
  /** Код журнала `SN-XXXXX`, если обращение с ним. */
  readonly logCode: string | null
}

export interface TicketPage {
  readonly items: readonly Ticket[]
  /** Курсор следующей страницы как пришёл с сервера; `null` — страниц больше нет. */
  readonly nextBefore: string | null
}

const isObj = (v: unknown): v is Record<string, unknown> => typeof v === 'object' && v !== null && !Array.isArray(v)
const MAX_TIME = 8.64e15
/** Всё, что меньше, — секунды (так отдаёт часть ручек): переводим в мс. */
const SECONDS_LIMIT = 1e11

function readTime(v: unknown): number | null {
  if (typeof v !== 'number' || !Number.isFinite(v) || v <= 0) return null
  const ms = v < SECONDS_LIMIT ? v * 1000 : v
  return ms < MAX_TIME ? ms : null
}

const oneOf = <T extends string>(list: readonly T[], v: unknown): T | null => (list as readonly string[]).includes(v as string) ? (v as T) : null

/** Какие обращения показывает чип: «Все» — всё, остальные — по статусу. */
export function filterTickets<T extends Pick<Ticket, 'status'>>(tickets: readonly T[], filter: TicketFilter): T[] {
  return filter === 'all' ? [...tickets] : tickets.filter((t) => t.status === filter)
}

// ---- «новый ответ» ----

/** Ключ `localStorage`: карта «id обращения → когда его открывали в последний раз (мс)». Сервер этого не знает. */
export const SEEN_KEY = 'sonar.support.seen'
/** Сколько обращений помним: старые отбрасываются, карта не растёт вечно. */
export const SEEN_LIMIT = 300

type SeenMessage = { at: number; id: number }
export type SeenMap = Readonly<Record<string, number | SeenMessage>>
const seenTime = (seen: number | SeenMessage | undefined): number => typeof seen === 'number' ? seen : seen?.at ?? 0
const messageId = (id: unknown): number | undefined =>
  typeof id === 'number' && Number.isSafeInteger(id) && id > 0 ? id : undefined

/** Читает карту из строки хранилища; кривое и чужое выбрасывается, пустая строка и мусор — пустая карта. */
export function parseSeen(raw: string | null): SeenMap {
  if (!raw) return {}
  let data: unknown
  try {
    data = JSON.parse(raw)
  } catch {
    return {}
  }
  if (!isObj(data)) return {}
  const entries: [string, number | SeenMessage][] = []
  for (const [id, entry] of Object.entries(data)) {
    if (!ID_RE.test(id)) continue
    if (validTime(entry)) entries.push([id, entry])
    else if (isObj(entry) && validTime(entry.at)) {
      const mid = messageId(entry.id)
      if (mid !== undefined) entries.push([id, { at: entry.at, id: mid }])
    }
  }
  return Object.fromEntries(entries)
}

/** Что лежит в хранилище: карта просмотров и отметка «с каких пор следим» (`since`, мс). */
export interface SeenStore {
  readonly since: number
  readonly seen: SeenMap
  /** Ключа в хранилище не было (или он негодный): `since` поставлен сейчас, запись нужно сохранить. */
  readonly fresh: boolean
}

const validTime = (v: unknown): v is number => typeof v === 'number' && Number.isFinite(v) && v > 0 && v < MAX_TIME

/** Читает хранилище `{since, seen}`. Ключа ещё нет — `since = now`: ответы, пришедшие до первого визита сюда, «новыми»
 *  не считаются (иначе при первом заходе загорелись бы все старые). Прежний вид (просто карта) читается как карта. */
export function parseSeenStore(raw: string | null, now: number): SeenStore {
  if (raw) {
    try {
      const data: unknown = JSON.parse(raw)
      if (isObj(data) && validTime(data.since)) return { since: data.since, seen: parseSeen(JSON.stringify(data.seen ?? null)), fresh: false }
    } catch {
      // негодная строка — как будто ключа нет
    }
  }
  return { since: now, seen: raw ? parseSeen(raw) : {}, fresh: true }
}

export function packSeenStore(store: Pick<SeenStore, 'since' | 'seen'>): string {
  return JSON.stringify({ since: store.since, seen: store.seen })
}

/** Отмечает обращение просмотренным в момент `at`; больше `limit` записей — отбрасываются самые давние. Время не откатывается назад. */
export function markSeen(seen: SeenMap, id: string, at: number, limit = SEEN_LIMIT, mid?: number): SeenMap {
  if (!ID_RE.test(id) || !validTime(at)) return seen
  const previous = seen[id]
  if (at < seenTime(previous) || (at === seenTime(previous) && typeof previous === 'object' && previous.id >= (mid ?? 0))) return seen
  const next = { ...seen, [id]: mid === undefined ? at : { at, id: mid } }
  const ids = Object.keys(next)
  if (ids.length <= limit) return next
  const keep = ids.sort((a, b) => seenTime(next[b]) - seenTime(next[a])).slice(0, limit)
  return Object.fromEntries(keep.map((k) => [k, next[k]]))
}

/** Точка «новый ответ»: ответили и это позже, чем человек открывал обращение; не открывал — позже `since` (первого
 *  захода сюда). Время и там и там серверное (`updatedAt`), часы устройства в сравнении не участвуют, кроме `since`. */
export function hasNewReply(t: Pick<Ticket, 'id' | 'status' | 'updatedAt' | 'lastMessageId'>, seen: SeenMap, since = 0): boolean {
  if (t.status !== 'answered') return false
  const entry = seen[t.id]
  const at = entry === undefined ? since : seenTime(entry)
  return t.updatedAt > at || (t.updatedAt === at && typeof entry === 'object' && (t.lastMessageId ?? 0) > entry.id)
}

// ---- вложения в сообщении ----

export type MediaKind = 'image' | 'video' | 'file'

/** Чем показать вложение: картинка, видео (плеер) или просто файл. HEIC браузеры почти не рисуют — только ссылка. */
export function mediaKind(f: Pick<SupportFile, 'mime' | 'name'>): MediaKind {
  const mime = f.mime.toLowerCase()
  if (/\.(heic|heif)$/i.test(f.name) || /^image\/hei[cf]/.test(mime)) return 'file'
  if (mime.startsWith('image/')) return 'image'
  if (mime.startsWith('video/')) return 'video'
  return 'file'
}

// ---- разбор ответов ----

export function readSupportFile(raw: unknown): SupportFile | null {
  if (!isObj(raw)) return null
  const id = typeof raw.id === 'string' || typeof raw.id === 'number' ? String(raw.id).trim() : ''
  if (!id) return null
  const name = typeof raw.name === 'string' && raw.name.trim() ? raw.name.trim() : id
  const size = typeof raw.size === 'number' && Number.isFinite(raw.size) && raw.size >= 0 ? raw.size : 0
  const mime = typeof raw.mime === 'string' ? raw.mime : ''
  return { id, name, size, mime }
}

function readTicket(raw: unknown): Ticket | null {
  if (!isObj(raw)) return null
  const id = typeof raw.id === 'string' || typeof raw.id === 'number' ? String(raw.id).trim() : ''
  if (!id || !ID_RE.test(id)) return null
  const kind = oneOf<TicketKind>(['support', 'bug', 'idea'], raw.kind)
  if (!kind) return null
  const createdAt = readTime(raw.created_at)
  if (createdAt === null) return null
  return {
    id,
    kind,
    topic: oneOf(TOPICS, raw.topic),
    platform: oneOf(PLATFORMS, raw.platform),
    status: oneOf(STATUSES, raw.status) ?? 'waiting',
    createdAt,
    updatedAt: readTime(raw.updated_at) ?? createdAt,
    ...(messageId(raw.last_message_id) === undefined ? {} : { lastMessageId: messageId(raw.last_message_id) }),
    preview: typeof raw.preview === 'string' ? raw.preview.trim() : '',
  }
}

/** Тело `GET /api/web/support/tickets`: `{items, next_before}`. Не тот вид — `null`. */
export function readTicketPage(raw: unknown): TicketPage | null {
  if (!isObj(raw) || !Array.isArray(raw.items)) return null
  const items = raw.items.flatMap((x) => {
    const t = readTicket(x)
    return t ? [t] : []
  })
  const next = typeof raw.next_before === 'string' ? raw.next_before : typeof raw.next_before === 'number' ? String(raw.next_before) : ''
  return { items, nextBefore: next === '' ? null : next }
}

function readMessage(raw: unknown): TicketMessage | null {
  if (!isObj(raw)) return null
  const author = raw.author === 'admin' ? 'admin' : raw.author === 'user' ? 'user' : null
  const createdAt = readTime(raw.created_at)
  if (!author || createdAt === null) return null
  const files = Array.isArray(raw.files) ? raw.files.flatMap((f) => readSupportFile(f) ?? []) : []
  const kind = typeof raw.file_kind === 'string' && raw.file_kind !== ''
  return {
    ...(messageId(raw.id) === undefined ? {} : { id: messageId(raw.id) }),
    author,
    text: typeof raw.text === 'string' ? raw.text : '',
    createdAt,
    files,
    telegramAttachment: kind && files.length === 0,
  }
}

/** Тело `GET /api/web/support/tickets/{id}`. */
export function readTicketDetail(raw: unknown): TicketDetail | null {
  const ticket = readTicket(raw)
  if (!ticket || !isObj(raw) || !Array.isArray(raw.messages)) return null
  const code = typeof raw.log_code === 'string' ? parseLogCode(raw.log_code) : null
  return {
    ...ticket,
    nextBefore: typeof raw.next_before === 'string' ? raw.next_before : null,
    messages: raw.messages.flatMap((m) => readMessage(m) ?? []),
    logCode: code?.state === 'ok' ? code.code : null,
  }
}

/** Ответ `POST /api/web/support/uploads`. */
export const readUpload = readSupportFile

/** `{id}` из `POST /api/web/support/tickets`. */
export function readCreatedId(raw: unknown): string | null {
  if (!isObj(raw)) return null
  const id = typeof raw.id === 'string' || typeof raw.id === 'number' ? String(raw.id).trim() : ''
  return ID_RE.test(id) ? id : null
}

/** Добавляет страницу к уже показанному, повтор по `id` (курсор мог сдвинуться) выбрасывает. */
export function mergeTickets(shown: readonly Ticket[], more: readonly Ticket[]): Ticket[] {
  const seen = new Set(shown.map((t) => t.id))
  return [...shown, ...more.filter((t) => !seen.has(t.id))]
}

/** Строка запроса страницы: первая — без `before`, следующая — с курсором как есть. */
export function ticketsQuery(before: string | null, limit = PAGE_SIZE): string {
  const q = new URLSearchParams({ limit: String(limit) })
  if (before !== null) q.set('before', before)
  return `?${q}`
}

// ---- хэш #support/<id> ----

const ID_RE = /^[A-Za-z0-9_-]{1,64}$/

/** `#support/12` → `12`; другая вкладка, пустой или кривой id — `null`. */
export function parseSupportHash(hash: string): string | null {
  let raw = hash.replace(/^#/, '')
  try {
    raw = decodeURIComponent(raw)
  } catch {
    return null
  }
  const [tab, id, ...rest] = raw.split('/')
  if (tab.toLowerCase() !== 'support' || rest.length > 0 || !id || !ID_RE.test(id)) return null
  return id
}

export const supportHash = (id: string | null): string => (id === null ? '#support' : `#support/${id}`)

// ---- подписи ----

export interface StatusLabels {
  readonly waiting: string
  readonly answered: string
  readonly closed: string
}

export const statusLabel = (status: TicketStatus, labels: StatusLabels): string => labels[status]

export interface SizeUnits {
  /** «{n} Б» */
  readonly b: string
  /** «{n} КБ» */
  readonly kb: string
  /** «{n} МБ» */
  readonly mb: string
}

/** «320 КБ», «4,5 МБ», «87 МБ»: до 10 МБ — один знак после запятой, дальше — целые. */
export function sizeLabel(bytes: number, units: SizeUnits, lang: Lang = 'ru'): string {
  const n = Math.max(0, Number.isFinite(bytes) ? bytes : 0)
  if (n < 1024) return units.b.replace('{n}', String(Math.round(n)))
  if (n < 1024 * 1024) return units.kb.replace('{n}', String(Math.round(n / 1024)))
  const mb = n / (1024 * 1024)
  const value = new Intl.NumberFormat(lang, { maximumFractionDigits: mb < 10 ? 1 : 0 }).format(mb)
  return units.mb.replace('{n}', value)
}

/** «7 дек., 14:05» — по языку страницы. */
export function ticketDate(ms: number, lang: Lang, timeZone?: string): string {
  return new Intl.DateTimeFormat(lang, { day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit', timeZone }).format(new Date(ms))
}

// ---- платформа по умолчанию ----

/** Где человек, судя по браузеру: iPhone / iPad → ios, Android → android, остальное — ПК. iPad в режиме «как Mac»
 *  называется Macintosh, но у него есть касания. */
export function defaultPlatform(userAgent: string, touchPoints = 0): TicketPlatform {
  if (/iPhone|iPad|iPod/i.test(userAgent)) return 'ios'
  if (/Macintosh/i.test(userAgent) && touchPoints > 1) return 'ios'
  if (/Android/i.test(userAgent)) return 'android'
  return 'windows'
}

// ---- файлы ----

/** Те же расширения, что принимает сервер (`server/sonar/support_store.py` `EXT_MIME`) — **менять в обоих местах**.
 *  Иначе сервер режет файл 415 ещё на заголовках, а браузер видит обрыв и пишет «нет связи». */
export const MEDIA_EXTENSIONS = ['jpg', 'jpeg', 'png', 'webp', 'gif', 'heic', 'mp4', 'mov', 'webm', 'm4v'] as const

/** Значение `accept=` для выбора файла. */
export const MEDIA_ACCEPT = MEDIA_EXTENSIONS.map((ext) => `.${ext}`).join(',')

export type FileProblem = 'too_big' | 'bad_type'

function extensionOf(name: string): string {
  const dot = name.lastIndexOf('.')
  return dot < 0 ? '' : name.slice(dot + 1).toLowerCase()
}

/** Подходит ли файл: картинка или видео из списка сервера, не больше 100 МБ. Смотрим на расширение — тип браузер
 *  иногда не знает (`.heic`); если тип есть, он должен быть картинкой или видео. Пустой файл тоже не годится. */
export function fileProblem(file: { name: string; size: number; type: string }): FileProblem | null {
  if (!(MEDIA_EXTENSIONS as readonly string[]).includes(extensionOf(file.name))) return 'bad_type'
  if (file.type !== '' && !/^(image|video)\//.test(file.type)) return 'bad_type'
  if (file.size <= 0) return 'bad_type'
  if (file.size > MAX_FILE_BYTES) return 'too_big'
  return null
}

// ---- код журнала ----

const CODE_ALPHABET = 'ABCDEFGHJKMNPQRSTUVWXYZ23456789'
const CODE_RE = new RegExp(`^SN([${CODE_ALPHABET}]{5})$`)

export type LogCode = { readonly state: 'empty' } | { readonly state: 'ok'; readonly code: string } | { readonly state: 'bad' }

/** Код из поля: регистр, пробелы, дефисы и подчёркивания прощаем, «SN7K4QX» → «SN-7K4QX». */
export function parseLogCode(raw: string): LogCode {
  const flat = raw.replace(/[\s\-_–—]+/g, '').toUpperCase()
  if (flat === '') return { state: 'empty' }
  const m = CODE_RE.exec(flat)
  return m ? { state: 'ok', code: `SN-${m[1]}` } : { state: 'bad' }
}

// ---- проверка формы ----

export type FormProblem = 'empty' | 'too_long' | 'too_many_files' | 'bad_code' | 'files_failed'

export interface FormInput {
  readonly text: string
  readonly files: number
  readonly filesFailed: number
  readonly logCode: string
}

/** Первая найденная проблема формы (или `null`). Загрузки в пути проверяются отдельно: форма их просто ждёт. */
export function formProblem(input: FormInput): FormProblem | null {
  const text = input.text.trim()
  if (text.length < 1) return 'empty'
  if ([...text].length > MAX_TEXT) return 'too_long'
  if (input.files > MAX_FILES) return 'too_many_files'
  if (input.filesFailed > 0) return 'files_failed'
  if (parseLogCode(input.logCode).state === 'bad') return 'bad_code'
  return null
}

export interface NewTicket {
  readonly kind: TicketKind
  readonly topic: TicketTopic | null
  readonly platform: TicketPlatform | null
  readonly text: string
  readonly logCode: string
  readonly fileIds: readonly string[]
}

/** Тело `POST /api/web/support/tickets`: пустое не отправляем, идея — только текст. */
export function ticketBody(t: NewTicket): Record<string, unknown> {
  const body: Record<string, unknown> = { kind: t.kind, text: t.text.trim() }
  if (t.kind === 'idea') return { ...body, platform: 'web' }
  if (t.kind === 'support' && t.topic) body.topic = t.topic
  body.platform = t.platform ?? 'web'
  const code = parseLogCode(t.logCode)
  if (code.state === 'ok') body.log_code = code.code
  if (t.fileIds.length > 0) body.files = [...t.fileIds]
  return body
}

// ---- ошибки сервера ----

export type SupportErrorKind =
  | 'unauthorized'
  | 'blocked'
  | 'log_code_unknown'
  | 'too_big'
  | 'bad_type'
  | 'storage_full'
  | 'too_many'
  | 'closed'
  | 'generic'

/** Какая это ошибка для человека. Сначала код сервера, потом статус; у загрузки файла `422` — «не тот тип». */
export function supportErrorKind(status: number, data: unknown, upload = false): SupportErrorKind {
  const code = errorCode(data)
  if (code === 'support_blocked') return 'blocked'
  if (code === 'log_code_unknown') return 'log_code_unknown'
  if (code === 'file_too_big' || status === 413) return 'too_big'
  if (code === 'storage_full' || status === 507) return 'storage_full'
  if (code === 'ticket_closed' || status === 409) return 'closed'
  if (code === 'too_many' || status === 429) return 'too_many'
  if (code === 'unauthorized' || status === 401) return 'unauthorized'
  if (status === 415 || (upload && status === 422) || code === 'bad_file_type' || code === 'unsupported_media_type') return 'bad_type'
  return 'generic'
}
