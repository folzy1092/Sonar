// «Обновить» страницу исполнителя, альбома, плейлиста (docs/COMMUNITY.md Э9): кнопка в шапке и F5, пока страница
// открыта. Браузерная перезагрузка Ctrl+R отключена в WebView2. Здесь — чистая часть: какая клавиша и один запуск за раз.

/** F5 без модификаторов (Ctrl+F5, Shift+F5 и автоповтор зажатой клавиши — мимо). */
export function isRefreshKey(e: Pick<KeyboardEvent, 'key' | 'ctrlKey' | 'altKey' | 'metaKey' | 'shiftKey' | 'repeat'>): boolean {
  return e.key === 'F5' && !e.ctrlKey && !e.altKey && !e.metaKey && !e.shiftKey && !e.repeat
}

export interface RefreshGate {
  /** Обновление идёт — второе не запускаем. */
  busy: boolean
  /** Нельзя (офлайн-режим) — ни запроса. */
  blocked: boolean
}

/** Одно обновление: уже идёт или нельзя — `skipped`; упало — `onError` (тихий тост), старые данные остаются у вызвавшего. */
export async function refreshOnce(gate: RefreshGate, run: () => Promise<void>, onError: (e: unknown) => void): Promise<'done' | 'skipped' | 'failed'> {
  if (gate.busy || gate.blocked) return 'skipped'
  gate.busy = true
  try {
    await run()
    return 'done'
  } catch (e) {
    onError(e)
    return 'failed'
  } finally {
    gate.busy = false
  }
}
