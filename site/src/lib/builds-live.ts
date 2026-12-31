// Выбор версии на странице «Скачать»: какие версии есть, решает сервер (`GET /api/builds/site`, API.md «Версии на
// сайте»). Здесь только разбор ответа и подписи; DOM — в `scripts/builds.ts`. Нет ответа или версия одна — страница
// остаётся как была: кнопки ведут на текущую сборку.
import { splitBuildVersion, versionText } from './build-version'
import { megabytes, type Platform } from './releases'
import { SITE_URL } from '../config'

export const MACOS_DMG_PATH = '/downloads/release/Sonar.dmg'

/** Канал сборки: `release` — выпуск для всех, `beta` и `dev` — тестовые, по правам человека. */
export type BuildChannel = 'release' | 'beta' | 'dev'

/** Порядок сегментов переключателя канала. */
export const CHANNEL_ORDER: readonly BuildChannel[] = ['release', 'beta', 'dev']

export interface SiteBuild {
  readonly tag: string
  /** Версия без `+N` (`0.5.0`). */
  readonly version: string
  /** Номер сборки: из `+N` в версии, у iPhone — из тега; нет — `null`. */
  readonly build: number | null
  /** Мс Unix; 0 — дата неизвестна. */
  readonly publishedAt: number
  /** Байты; 0 — размер неизвестен. */
  readonly size: number
  readonly url: string
  readonly current: boolean
  /** Канал сборки; нет в ответе или незнакомый — `release`. */
  readonly channel: BuildChannel
}

export type SiteBuilds = Readonly<Record<Platform, readonly SiteBuild[]>> & {
  /** Каналы зрителя от старшего к младшему, как отдал сервер; нет в ответе — только `release`. */
  readonly channels: readonly BuildChannel[]
  /** Only a verified, current, public installer; no update archives or closed builds. */
  readonly macos?: readonly SiteBuild[]
}

const isChannel = (v: unknown): v is BuildChannel => typeof v === 'string' && (CHANNEL_ORDER as readonly string[]).includes(v)

/** Канал записи: незнакомое и пустое — `release`. */
export function readChannel(v: unknown): BuildChannel {
  return isChannel(v) ? v : 'release'
}

/** `channels` из корня ответа: незнакомое выкидываем, повторы убираем, порядок сервера сохраняем; пусто — `['release']`. */
export function readChannels(v: unknown): readonly BuildChannel[] {
  const list = Array.isArray(v) ? [...new Set(v.filter(isChannel))] : []
  return list.length > 0 ? list : ['release']
}

/** Только сборки выпуска: главная показывает их, а не текущую сборку CI из канала dev. */
export function releaseOnly(builds: SiteBuilds): SiteBuilds {
  const only = (list: readonly SiteBuild[]) => list.filter((b) => b.channel === 'release')
  return { windows: only(builds.windows), ios: only(builds.ios), android: only(builds.android), macos: only(builds.macos ?? []), channels: ['release'] }
}

const FIELD_MAX = 80
const LIST_MAX = 50

function str(v: unknown, max = FIELD_MAX): string {
  return typeof v === 'string' ? v.trim().slice(0, max) : ''
}

/** Свой адрес сайта (`/…`) или `https://…`; всё остальное (`javascript:`, `//хост`) в `href` не пускаем. */
export function isSafeUrl(url: string): boolean {
  return /^https:\/\/[^\s<>"']+$/.test(url) || /^\/(?!\/)[^\s<>"']*$/.test(url)
}

function readBuild(raw: unknown, platform: Platform | 'macos'): SiteBuild | null {
  if (!raw || typeof raw !== 'object') return null
  const b = raw as Record<string, unknown>
  const { version, build: versionBuild } = splitBuildVersion(str(b.version))
  const url = str(b.url, 500)
  if (!version || !isSafeUrl(url)) return null
  if (platform === 'macos' && (b.channel !== 'release' || b.current !== true ||
      (url !== MACOS_DMG_PATH && url !== SITE_URL + MACOS_DMG_PATH))) return null
  const at = typeof b.published_at === 'number' && Number.isFinite(b.published_at) && b.published_at > 0 ? b.published_at : 0
  const size = typeof b.size === 'number' && Number.isFinite(b.size) && b.size > 0 ? b.size : 0
  const tag = str(b.tag)
  // у iPhone номер сборки лежит в теге; у Windows число в конце тега — часть версии, не сборка
  const tagBuild = platform === 'ios' ? buildNumber(tag) : ''
  const build = versionBuild ?? (tagBuild ? Number(tagBuild) : null)
  return { tag, version, build, publishedAt: at, size, url, current: b.current === true, channel: readChannel(b.channel) }
}

/** Ответ `/api/builds/site`: порядок — как у сервера, кривые записи пропускаем; не тот формат — `null`. */
export function parseSiteBuilds(json: unknown): SiteBuilds | null {
  if (!json || typeof json !== 'object') return null
  const raw = json as Record<string, unknown>
  const list = (v: unknown, platform: Platform | 'macos'): SiteBuild[] =>
    Array.isArray(v) ? v.slice(0, LIST_MAX).flatMap((item) => readBuild(item, platform) ?? []) : []
  return {
    windows: list(raw.windows, 'windows'),
    ios: list(raw.ios, 'ios'),
    android: list(raw.android, 'android'),
    macos: list(raw.macos, 'macos').slice(0, 1).map((b) => ({ ...b, url: MACOS_DMG_PATH })),
    channels: readChannels(raw.channels),
  }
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
  const version = versionText(b.version)
  return tail ? `${version} · ${tail}` : version
}

/** «18.0 МБ»: число и подпись единицы из `t('МБ')`; размер неизвестен — пусто. */
export function sizeLabel(bytes: number, unit: string): string {
  return bytes > 0 ? `${megabytes(bytes)} ${unit}` : ''
}

/** Номер сборки iPhone из тега (`ios-build-751` → `751`); нет числа в конце — пусто. */
export function buildNumber(tag: string): string {
  return /(\d+)$/.exec(tag)?.[1] ?? ''
}
