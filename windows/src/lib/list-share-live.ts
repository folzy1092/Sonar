// «Живая» ссылка на свой плейлист Sonar (решение владельца 2026-12-07): после «Поделиться» любая правка плейлиста
// тихо переотправляет снимок тем же `POST /api/share` с `source: pl:<id>` — сервер отдаёт тот же код и перезаписывает
// состав. Здесь — чистая часть: множество «расшарено», debounce на плейлист, «пропущено» и последние тела
// (`ResendLedger`); запросы — `list-share-live.svelte.ts`.
//
// Правила, общие с iPhone (`ListShareLive.swift`) — менять в обоих местах:
// - правка (или `sync-applied` с изменениями) → через ~3 с тишины снимок уходит на сервер;
// - тело совпало с последним успешно отправленным — не шлём;
// - пропуск без сети / без входа не теряется: id ждёт следующего синка (сеть и вход вернулись) и уходит тогда;
// - правка с другого устройства (синк применил изменения) → переотправка всех расшаренных (с дедупом по телу);
// - выход из аккаунта (в т. ч. отозванная сессия или бан) очищает набор расшаренных, пропущенные и последние тела.

export const SHARED_KEY = 'sonar.shared_lists'
/** Тишина после последней правки, после которой снимок уходит на сервер. */
export const RESEND_MS = 3000
const LIMIT = 500

type Reader = Pick<Storage, 'getItem'>
type Writer = Pick<Storage, 'setItem'>

export function readShared(storage: Reader | undefined = globalThis.localStorage): string[] {
  try {
    const v = JSON.parse(storage?.getItem(SHARED_KEY) ?? '[]')
    return Array.isArray(v) ? v.filter((x): x is string => typeof x === 'string') : []
  } catch {
    return []
  }
}

export function writeShared(ids: Iterable<string>, storage: Writer | undefined = globalThis.localStorage) {
  try {
    storage?.setItem(SHARED_KEY, JSON.stringify([...ids].slice(-LIMIT)))
  } catch {
    // без памяти ссылка просто перестанет обновляться после перезапуска — не страшно
  }
}

/** Свой плейлист из `source` тела (`pl:<id>`); иначе null. */
export function playlistIdOfSource(source: string | undefined): string | null {
  return source?.startsWith('pl:') && source.length > 3 ? source.slice(3) : null
}

/**
 * Что помнит живая ссылка в памяти (не в localStorage): «пропущено без сети / без входа» и тело, которое ушло на сервер
 * последним. Первое переотправляется после `sync-applied`, второе не даёт слать одно и то же (правка с другого
 * устройства часто ничего не меняет в составе).
 */
export class ResendLedger {
  private pendingIds = new Set<string>()
  private sentBodies = new Map<string, string>()

  /** Отправка пропущена (нет сети или входа) — вспомнить на следующем синке. */
  defer(id: string) {
    this.pendingIds.add(id)
  }

  /** Забрать пропущенные (и очистить список). */
  takePending(): string[] {
    const out = [...this.pendingIds]
    this.pendingIds.clear()
    return out
  }

  /** Совпадает с последним успешно отправленным — слать не надо. */
  isSame(id: string, body: unknown): boolean {
    return this.sentBodies.get(id) === JSON.stringify(body)
  }

  /** Отправка удалась. */
  sent(id: string, body: unknown) {
    this.pendingIds.delete(id)
    this.sentBodies.set(id, JSON.stringify(body))
  }

  forget(id: string) {
    this.pendingIds.delete(id)
    this.sentBodies.delete(id)
  }

  clear() {
    this.pendingIds.clear()
    this.sentBodies.clear()
  }

  get size() {
    return this.pendingIds.size + this.sentBodies.size
  }
}

/** Одна отложенная задача на ключ: новый вызов сдвигает срок, `cancel` снимает. */
export function keyedDebounce(run: (key: string) => void, ms = RESEND_MS) {
  const timers = new Map<string, ReturnType<typeof setTimeout>>()
  const cancel = (key: string) => {
    const t = timers.get(key)
    if (t !== undefined) clearTimeout(t)
    timers.delete(key)
  }
  return {
    schedule(key: string) {
      cancel(key)
      timers.set(
        key,
        setTimeout(() => {
          timers.delete(key)
          run(key)
        }, ms),
      )
    },
    cancel,
    cancelAll() {
      for (const t of timers.values()) clearTimeout(t)
      timers.clear()
    },
  }
}
