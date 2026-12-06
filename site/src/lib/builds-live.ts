// Выбор версии на странице «Скачать»: какие версии есть, решает сервер (`GET /api/builds/site`, API.md «Версии на
// сайте»). Здесь только разбор ответа и подписи; DOM — в `scripts/builds.ts`. Нет ответа или версия одна — страница
// остаётся как была: кнопки ведут на текущую сборку.
import { megabytes, type Platform } from './releases'

export interface SiteBuild {
  readonly tag: string
  readonly version: string
  /** Мс Unix; 0 — дата неизвестна. */
  readonly publishedAt: number
  /** Байты; 0 — размер неизвестен. */
  readonly size: number
  readonly notes: Readonly<Record<string, string>>
  readonly url: string
  readonly current: boolean
}

export type SiteBuilds = Readonly<Record<Platform, readonly SiteBuild[]>>

const NOTES_MAX = 4000 // как `NOTES_MAX` в server/sonar/builds.py
const FIELD_MAX = 80
const LIST_MAX = 50

function str(v: unknown, max = FIELD_MAX): string {
  return typeof v === 'string' ? v.trim().slice(0, max) : ''
}

/** Свой адрес сайта (`/…`) или `https://…`; всё остальное (`javascript:`, `//хост`) в `href` не пускаем. */
export function isSafeUrl(url: string): boolean {
  return /^https:\/\/[^\s<>"']+$/.test(url) || /^\/(?!\/)[^\s<>"']*$/.test(url)
}

function notesOf(raw: unknown): Record<string, string> {
  const out: Record<string, string> = {}
  if (!raw || typeof raw !== 'object') return out
  for (const [lang, text] of Object.entries(raw as Record<string, unknown>)) {
    const clean = str(text, NOTES_MAX)
    if (/^[a-z]{2,3}$/.test(lang) && clean) out[lang] = clean
  }
  return out
}

function readBuild(raw: unknown): SiteBuild | null {
  if (!raw || typeof raw !== 'object') return null
  const b = raw as Record<string, unknown>
  const version = str(b.version)
  const url = str(b.url, 500)
  if (!version || !isSafeUrl(url)) return null
  const at = typeof b.published_at === 'number' && Number.isFinite(b.published_at) && b.published_at > 0 ? b.published_at : 0
  const size = typeof b.size === 'number' && Number.isFinite(b.size) && b.size > 0 ? b.size : 0
  return { tag: str(b.tag), version, publishedAt: at, size, notes: notesOf(b.notes), url, current: b.current === true }
}

/** Ответ `/api/builds/site`: порядок — как у сервера, кривые записи пропускаем; не тот формат — `null`. */
export function parseSiteBuilds(json: unknown): SiteBuilds | null {
  if (!json || typeof json !== 'object') return null
  const raw = json as Record<string, unknown>
  const list = (v: unknown): SiteBuild[] =>
    Array.isArray(v) ? v.slice(0, LIST_MAX).flatMap((item) => readBuild(item) ?? []) : []
  return { windows: list(raw.windows), ios: list(raw.ios) }
}

/** День выпуска по языку страницы: `Dec 5, 2026`; нет даты — пусто. `timeZone` — для тестов. */
export function dateLabel(publishedAt: number, lang: string, timeZone?: string): string {
  if (!publishedAt) return ''
  try {
    return new Intl.DateTimeFormat(lang, { day: 'numeric', month: 'short', year: 'numeric', timeZone }).format(new Date(publishedAt))
  } catch {
    return ''
  }
}

/** Подпись пункта: «0.4.0 · текущая» или «0.3.2 · 5 дек. 2026»; нет даты — только версия. */
export function optionLabel(b: SiteBuild, lang: string, currentWord: string, timeZone?: string): string {
  const tail = b.current ? currentWord : dateLabel(b.publishedAt, lang, timeZone)
  return tail ? `${b.version} · ${tail}` : b.version
}

/** «Что нового» на языке страницы, иначе английский, иначе русский; ничего нет — пустая строка. */
export function pickNotes(notes: Readonly<Record<string, string>>, lang: string): string {
  return notes[lang] || notes.en || notes.ru || ''
}

/** «18.0 МБ»: число и подпись единицы из `t('МБ')`; размер неизвестен — пусто. */
export function sizeLabel(bytes: number, unit: string): string {
  return bytes > 0 ? `${megabytes(bytes)} ${unit}` : ''
}

/** Номер сборки iPhone из тега (`ios-build-751` → `751`); нет числа в конце — пусто. */
export function buildNumber(tag: string): string {
  return /(\d+)$/.exec(tag)?.[1] ?? ''
}
