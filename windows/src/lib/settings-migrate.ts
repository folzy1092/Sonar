// Старые значения настроек, которые больше не существуют, — к их замене. Чистая функция: на входе то,
// что прочитано из базы, на выходе новый объект (исходный не меняется). В базе значение поправится
// при следующей записи этой настройки.

/** Ключ → (старое значение → новое). */
const LEGACY: Record<string, Record<string, unknown>> = {
  // «Незнакомое» убрано из Sonar Mix (решение владельца 2026-11-18) — сохранённое читается как «Обычное»
  'wave.mode': { new: 'own' },
  // стиль вкладок «Полный» от «По умолчанию» не отличался и убран из «Вида» (2026-11-18)
  'tabs.style': { full: 'default', round: 'default' },
  'appearance.window_buttons': { auto: 'windows' },
  // «Снизу внутри» убрано из позиций мини-плеера (2026-11-18): ближе всего к нему — плавающий над низом
  'mini.position': { bottom_inset: 'floating' },
  // прогресс мини-плеера стал списком — можно несколько сразу (2026-11-18)
  'mini.progress': { line: ['line'], background: ['background'], cover: ['cover'] },
}

/** Ключ, заменённый другим: из старого значения выводится новое, если новое ещё не сохранено. */
const RENAMED: { from: string; to: string; value: (old: unknown) => unknown }[] = [
  // переключатель «Горячие клавиши по всей системе» → область «В приложении · Поверх окон · Везде» (2026-11-18)
  { from: 'hotkeys.enabled', to: 'hotkeys.scope', value: (on) => (on === true ? 'global' : 'app') },
]

export function migrateSettings(values: Record<string, unknown>): Record<string, unknown> {
  const fixes = Object.entries(LEGACY).flatMap(([key, map]) => {
    const v = values[key]
    return typeof v === 'string' && v in map ? [[key, map[v]] as const] : []
  })
  const renamed = RENAMED.flatMap((r) => (r.from in values && !(r.to in values) ? [[r.to, r.value(values[r.from])] as const] : []))
  const all = [...fixes, ...renamed]
  return all.length ? { ...values, ...Object.fromEntries(all) } : values
}

/** Разовый перевод стиля вкладок с прежнего умолчательного «Чёлка» на «Вкладки в заголовке» (умолчание сменилось
 *  2026-12-11). Чистая функция: `switched` — флаг `tabs.titlebar_switched`, `style` — текущий `tabs.style`.
 *  Возвращает новый стиль или `null`, если стиль менять не надо; флаг ставит вызывающий после первой проверки. */
export function titlebarSwitchTarget(switched: boolean, style: string): 'titlebar' | null {
  return !switched && style === 'notch' ? 'titlebar' : null
}
