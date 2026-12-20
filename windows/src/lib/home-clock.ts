/** Часть суток для приветствия и подборки. Подписи DAYPART_TEXT — ключи перевода, `t()` при показе. */
export type Daypart = 'morning' | 'day' | 'evening' | 'night'

export function daypart(hour: number): Daypart {
  if (hour >= 5 && hour < 12) return 'morning'
  if (hour >= 12 && hour < 18) return 'day'
  if (hour >= 18 && hour < 23) return 'evening'
  return 'night'
}

export const DAYPART_TEXT: Record<Daypart, { hello: string; mix: string }> = {
  morning: { hello: 'Доброе утро', mix: 'Твоё утро' },
  day: { hello: 'Добрый день', mix: 'Твой день' },
  evening: { hello: 'Добрый вечер', mix: 'Твой вечер' },
  night: { hello: 'Доброй ночи', mix: 'Твоя ночь' },
}

/** Проверяем границы по местным часам; таймзона окна может смениться без события. */
export function watchLocalHour(update: (hour: number) => void, doc = document, win = window) {
  let timer: number | undefined
  function refresh() {
    win.clearTimeout(timer)
    if (doc.hidden) return
    const now = new Date()
    update(now.getHours())
    timer = win.setTimeout(refresh, 60_000 - (now.getSeconds() * 1000 + now.getMilliseconds()))
  }
  doc.addEventListener('visibilitychange', refresh)
  win.addEventListener('focus', refresh)
  win.addEventListener('pageshow', refresh)
  refresh()
  return () => {
    win.clearTimeout(timer)
    doc.removeEventListener('visibilitychange', refresh)
    win.removeEventListener('focus', refresh)
    win.removeEventListener('pageshow', refresh)
  }
}

export function recentColumns(width: number, gap = 8): number {
  return Math.max(1, Math.min(6, Math.floor((width + gap) / (280 + gap))))
}

export function recentLayoutForColumns(count: number, columns: number) {
  // До 30 реальных треков независимо от окна: лишние колонки листаются, а не отбрасываются.
  const visible = Math.min(count, 30)
  return { columns, visible, rows: Math.min(5, Math.ceil(visible / columns)) }
}

export function recentLayout(count: number, width: number, gap = 8) {
  return recentLayoutForColumns(count, recentColumns(width, gap))
}
