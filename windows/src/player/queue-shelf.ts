// Ручные снимки живут на устройстве. Ключ не зависит от перевыпуска сессии
// и не содержит её токен. Позиции и вхождения использует штатный формат снимка.
import { parseSnapshot, type SnapshotBody } from './snapshot'

export function queueOwner(server: string, account: string | null) {
  if (!account) return null
  if (account === 'local') return 'guest'
  try {
    const url = new URL(server)
    return /^https?:$/.test(url.protocol) ? JSON.stringify([url.origin, account]) : null
  } catch { return null }
}

export interface QueueLabel {
  name: string
  title: string
  positionMs: number
  count: number
  shuffle: boolean
  date: number
}

export function queueLabel(name: string, snap: SnapshotBody): QueueLabel {
  return { name, title: snap.tracks[snap.index].title, positionMs: snap.position_ms,
    count: snap.tracks.length, shuffle: snap.shuffle, date: snap.saved_at }
}

// Список имён не читает тысячи треков каждого снимка. Метка и данные фиксируются одной транзакцией.
function database() {
  return new Promise<IDBDatabase>((resolve, reject) => {
    const open = indexedDB.open('sonar.queues.v1', 1)
    open.onupgradeneeded = () => {
      open.result.createObjectStore('names')
      open.result.createObjectStore('queues')
    }
    open.onerror = () => reject(open.error)
    open.onsuccess = () => resolve(open.result)
  })
}

async function run<T>(mode: IDBTransactionMode, task: (queues: IDBObjectStore, names: IDBObjectStore) => IDBRequest<T>) {
  const db = await database()
  try {
    return await new Promise<T>((ok, fail) => {
      const tx = db.transaction(['queues', 'names'], mode)
      tx.onabort = () => fail(tx.error)
      const request = task(tx.objectStore('queues'), tx.objectStore('names'))
      tx.oncomplete = () => ok(request.result)
    })
  } finally { db.close() }
}

export async function queueLabels(owner: string): Promise<QueueLabel[]> {
  const list: QueueLabel[] = await run('readonly', (_, labels) =>
    labels.getAll(IDBKeyRange.bound([owner], [owner, []])))
  return list.sort((a, b) => b.date - a.date)
}

export function rememberQueue(owner: string, name: string, snap: SnapshotBody) {
  if (!name.trim() || name.length > 80) throw new Error('invalid name')
  const data = JSON.stringify(snap)
  const label = queueLabel(name, snap)
  return run('readwrite', (queues, names) => {
    queues.add(data, [owner, name])
    return names.add(label, [owner, name])
  })
}

export async function recallQueue(owner: string, name: string, account: string) {
  const data = await run('readonly', queues => queues.get([owner, name]))
  return parseSnapshot(data, account)
}

export async function forgetQueue(owner: string, name: string) {
  await run('readwrite', (queues, names) => {
    queues.delete([owner, name])
    return names.delete([owner, name])
  })
}
