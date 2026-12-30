// Полка плейлистов сервиса в Медиатеке (PACK_1 §7): «грузится» ≠ «пусто». Пустое состояние «Все плейлисты … уже
// перенесены» — только когда ответ пришёл и после вычета перенесённых пусто; пока ждём — скелет; ошибка — своя строка.
// Списки кэшируются (память + localStorage): при следующем входе показываем сохранённое сразу и тихо обновляем.
import type { ServicePlaylist } from './api'

/** `empty` — всё перенесено в Sonar; `none` — у сервиса плейлистов нет вовсе. */
export type ShelfState = 'loading' | 'off' | 'list' | 'empty' | 'none' | 'error'

/** `total` — сколько плейлистов у сервиса до вычета перенесённых; `libraryReady` — свои плейлисты Sonar уже загружены
 *  (до этого вычитать нечего — перенесённые мелькнули бы и пропали). */
export function shelfState(o: {
  statusKnown: boolean
  connected: boolean
  loaded: boolean
  shown: number
  failed: boolean
  total?: number
  libraryReady?: boolean
}): ShelfState {
  if (!o.statusKnown) return 'loading'
  if (!o.connected) return 'off'
  if (o.libraryReady === false) return 'loading'
  if (o.shown > 0) return 'list'
  if (!o.loaded) return 'loading'
  if (o.failed) return 'error'
  return o.total === 0 ? 'none' : 'empty'
}

const KEY = 'sonar.service_playlists'

/** Сохранённые списки по сервисам (битое или нет хранилища — пусто). */
export function readCache(storage: Pick<Storage, 'getItem'> | undefined = globalThis.localStorage): Record<string, ServicePlaylist[]> {
  try {
    const raw = storage?.getItem(KEY)
    const v = raw ? JSON.parse(raw) : null
    if (!v || typeof v !== 'object' || Array.isArray(v)) return {}
    // только списки: битая запись не должна уронить страницу
    return Object.fromEntries(Object.entries(v).filter(([id, list]) => id !== 'ym' && Array.isArray(list))) as Record<string, ServicePlaylist[]>
  } catch {
    return {}
  }
}

export function writeCache(lists: Record<string, ServicePlaylist[]>, storage: Pick<Storage, 'setItem'> | undefined = globalThis.localStorage) {
  try {
    // A provider-only cache key cannot tell one Yandex login from another. Its
    // private shelf is retained in memory only, and fetched fresh on a new view.
    const { ym: _privateYandex, ...others } = lists
    storage?.setItem(KEY, JSON.stringify(others))
  } catch {
    // нет места или приватный режим — просто без кэша
  }
}
