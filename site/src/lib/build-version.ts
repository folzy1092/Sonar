// Сервер и манифесты отдают `0.5.0+12` (semver-метка сборки). На публичных экранах Windows — только версия.
import type { Platform } from './releases'

/** Точный номер Windows виден в кабинете только в канале разработчика. */
export function visibleBuild(platform: Platform, build: number | null, dev = false): number | null {
  return platform === 'windows' && !dev ? null : build
}

export interface SplitVersion {
  readonly version: string
  /** Номер сборки из `+N`; нет метки — `null`. */
  readonly build: number | null
}

const WITH_BUILD_RE = /^(.+?)\+(\d+)$/

/** `0.5.0+12` → `{ version: '0.5.0', build: 12 }`; `0.4.355` → `{ version: '0.4.355', build: null }`. */
export function splitBuildVersion(raw: string): SplitVersion {
  const m = WITH_BUILD_RE.exec(raw.trim())
  if (!m) return { version: raw.trim(), build: null }
  const build = Number(m[2])
  return { version: m[1], build: Number.isSafeInteger(build) ? build : null }
}

/**
 * Подпись версии по шаблонам из `t()`: с номером сборки — `withBuild` («версия {v}, сборка {b}»), без — `plain`
 * («версия {v}»). Шаблоны приходят из разметки, чтобы переводы оставались там.
 */
export function versionText(version: string, build: number | null, withBuild: string, plain: string): string {
  const template = build === null ? plain : withBuild
  return template.replace('{v}', version).replace('{b}', build === null ? '' : String(build))
}
