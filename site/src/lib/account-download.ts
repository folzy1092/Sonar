// Вкладка «Скачать» кабинета (docs/WEB_ACCOUNT.md Э7): чистая логика без DOM и сети — какие платформы показать сверху
// («Для твоих устройств») и какие ниже («Другие платформы»), почему платформа попала наверх, какая сборка текущая и какие
// старые. Список версий разбирает `lib/builds-live.ts`, устройства — `lib/account-security.ts`. Живая часть —
// `scripts/account-download.ts`.
import type { SecurityDevice } from './account-security'
import type { SiteBuild, SiteBuilds } from './builds-live'
import type { Platform } from './releases'

/** Канал сборок. Сейчас сервер отдаёт один список (релиз); бета и выбор по человеку — Э9. */
export type BuildChannel = 'release'
export const DEFAULT_CHANNEL: BuildChannel = 'release'

/** Порядок платформ в «Других платформах». */
export const PLATFORM_ORDER: readonly Platform[] = ['windows', 'ios', 'android']

/** Платформа браузера, в котором открыт сайт; Mac, Linux и всё незнакомое — `null` (сборок под них нет). */
export function browserPlatform(userAgent: string, touchPoints = 0): Platform | null {
  if (/iPhone|iPad|iPod/i.test(userAgent)) return 'ios'
  // iPad в режиме «настольного сайта» зовётся Macintosh, но у него есть касания
  if (userAgent.includes('Macintosh') && touchPoints > 1) return 'ios'
  if (/Android/i.test(userAgent)) return 'android'
  if (/Windows/i.test(userAgent)) return 'windows'
  return null
}

/** Список версий платформы для канала. Канал пока один — Э9 добавит выбор бета / релиз здесь, а не в разметке. */
export function buildsFor(builds: SiteBuilds, platform: Platform, _channel: BuildChannel = DEFAULT_CHANNEL): readonly SiteBuild[] {
  return builds[platform]
}

/** Платформы, у которых для канала есть хотя бы одна сборка, в порядке `PLATFORM_ORDER`. */
export function availablePlatforms(builds: SiteBuilds, channel: BuildChannel = DEFAULT_CHANNEL): Platform[] {
  return PLATFORM_ORDER.filter((p) => buildsFor(builds, p, channel).length > 0)
}

const isBuildPlatform = (p: string): p is Platform => (PLATFORM_ORDER as readonly string[]).includes(p)

/** Платформы живых сессий (без браузерных и незнакомых) от самой свежей к старой; у одной платформы — свежайшее время. */
export function sessionPlatforms(sessions: readonly SecurityDevice[]): Platform[] {
  const seen = new Map<Platform, number>()
  for (const d of sessions) {
    if (!isBuildPlatform(d.platform)) continue
    const at = d.lastSeenAt ?? -1
    seen.set(d.platform, Math.max(seen.get(d.platform) ?? -1, at))
  }
  return [...seen.entries()].sort((a, b) => b[1] - a[1]).map(([p]) => p)
}

export interface PlatformSplit {
  readonly mine: Platform[]
  readonly other: Platform[]
}

/**
 * Порядок строк. Сверху: платформа браузера, затем платформы живых сессий по свежести. Ниже: остальные.
 * Платформа без сборки (`available`) не попадает никуда.
 */
export function splitPlatforms(sessions: readonly SecurityDevice[], browser: Platform | null, available: readonly Platform[]): PlatformSplit {
  const has = new Set(available)
  const wanted = [...(browser ? [browser] : []), ...sessionPlatforms(sessions)]
  const mine = [...new Set(wanted)].filter((p) => has.has(p))
  const other = PLATFORM_ORDER.filter((p) => has.has(p) && !mine.includes(p))
  return { mine, other }
}

export type PlatformReason = { readonly kind: 'here' } | { readonly kind: 'device'; readonly name: string }

/** Почему платформа наверху: открыт сайт с неё («с этого устройства») или есть вход оттуда (имя последнего устройства). */
export function platformReason(platform: Platform, sessions: readonly SecurityDevice[], browser: Platform | null): PlatformReason | null {
  if (platform === browser) return { kind: 'here' }
  let latest: SecurityDevice | null = null
  for (const d of sessions) {
    if (d.platform !== platform) continue
    if (!latest || (d.lastSeenAt ?? -1) > (latest.lastSeenAt ?? -1)) latest = d
  }
  return latest ? { kind: 'device', name: latest.name } : null
}

export interface VersionSplit {
  readonly current: SiteBuild | null
  readonly older: readonly SiteBuild[]
}

/** Текущая сборка — помеченная сервером (нет пометки — первая в списке); остальные — «Другие версии» в порядке сервера. */
export function splitVersions(list: readonly SiteBuild[]): VersionSplit {
  if (list.length === 0) return { current: null, older: [] }
  const index = Math.max(0, list.findIndex((b) => b.current))
  return { current: list[index], older: list.filter((_, i) => i !== index) }
}
