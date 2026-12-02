// Версии для блока «Скачать»: при сборке — iOS из `updates/ios-update.json`, Windows — последняя из changelog;
// на странице обе уточняются у своего сервера (`/api/updates/<windows|ios>/release.json`, выпуск из админки).
// «Что нового» — `updates/changelog.json`. GitHub страница не трогает.
import changelog from '../../../updates/changelog.json'
import iosUpdate from '../../../updates/ios-update.json'

export type Platform = 'windows' | 'ios'

export interface ChangelogEntry {
  readonly version: string
  readonly date: string
  readonly platform: Platform
  readonly title: string
  readonly changes: readonly string[]
}

export const CHANGELOG = changelog as readonly ChangelogEntry[]

export const IOS = {
  version: iosUpdate.version,
  build: iosUpdate.build,
  notes: iosUpdate.notes,
  minOs: '18',
} as const

const WINDOWS_TAG_RE = /^windows-v(\d+\.\d+\.\d+)$/

/** `windows-v0.1.23` → `0.1.23`; чужой тег (iOS и т. п.) → null. */
export function windowsVersionFromTag(tag: unknown): string | null {
  if (typeof tag !== 'string') return null
  return WINDOWS_TAG_RE.exec(tag)?.[1] ?? null
}

/** Сравнение версий `a.b.c` по числам. */
export function compareVersions(a: string, b: string): number {
  const pa = a.split('.').map(Number)
  const pb = b.split('.').map(Number)
  for (let i = 0; i < Math.max(pa.length, pb.length); i++) {
    const d = (pa[i] ?? 0) - (pb[i] ?? 0)
    if (d !== 0) return d
  }
  return 0
}

/** Последняя запись changelog для платформы (по версии, не по порядку в файле). */
export function latestEntry(platform: Platform, entries: readonly ChangelogEntry[] = CHANGELOG): ChangelogEntry | null {
  return entries
    .filter((e) => e.platform === platform)
    .reduce<ChangelogEntry | null>((best, e) => (!best || compareVersions(e.version, best.version) > 0 ? e : best), null)
}

const MB = 1024 * 1024

/** Размер файла в мегабайтах с одной цифрой после запятой: `12.4`. */
export function megabytes(bytes: number): string {
  return (Math.round((bytes / MB) * 10) / 10).toFixed(1)
}

/** Версия из ответа `GET /api/updates/windows/release.json` (формат `tauri-plugin-updater`); нет сборки (404) или мусор → null. */
export function parseUpdateManifest(json: unknown): string | null {
  if (!json || typeof json !== 'object') return null
  const version = (json as { version?: unknown }).version
  return typeof version === 'string' && /^\d+\.\d+\.\d+$/.test(version) ? version : null
}

export interface IosRelease {
  readonly version: string
  readonly build: number
  /** «Что нового» с сервера, уже на языке запроса (`?lang=`); пусто — оставить текст из сборки сайта. */
  readonly notes: string
}

const NOTES_MAX = 4000 // как `NOTES_MAX` в server/sonar/builds.py

/** Сборка из `GET /api/updates/ios/release.json` (формат `ios-update.json`); выключено, нет сборки или мусор → null. */
export function parseIosManifest(json: unknown): IosRelease | null {
  if (!json || typeof json !== 'object') return null
  const { enabled, version, build, notes } = json as { enabled?: unknown; version?: unknown; build?: unknown; notes?: unknown }
  if (enabled === false) return null
  if (typeof version !== 'string' || !/^\d+\.\d+\.\d+$/.test(version)) return null
  if (typeof build !== 'number' || !Number.isInteger(build) || build <= 0) return null
  return { version, build, notes: typeof notes === 'string' ? notes.trim().slice(0, NOTES_MAX) : '' }
}
