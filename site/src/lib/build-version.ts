// Версия сборки с номером: сервер и манифесты отдают 0.5.0+12. Номер остается в данных,
// но при выводе на сайте показываем только пользовательскую версию.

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

/** Текст сайта: отображаем версию без метаданных сборки, числа в технических данных не меняются. */
export function versionText(raw: string, template = '{v}'): string {
  return template.replace('{v}', () => splitBuildVersion(raw).version)
}
