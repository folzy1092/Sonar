// «Живая» ссылка на свой плейлист Sonar (решение владельца 2026-12-07): после «Поделиться» любая правка плейлиста
// тихо переотправляет снимок тем же `POST /api/share` с `source: pl:<id>` — сервер отдаёт тот же код и перезаписывает
// состав. Здесь — чистая часть: множество «расшарено» и debounce на плейлист; запросы — `list-share-live.svelte.ts`.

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
  }
}
