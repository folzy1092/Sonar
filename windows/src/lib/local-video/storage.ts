// Store just the browser-granted read handle and an offset, in this device's IndexedDB.
// Never store a filename/path in synced settings. Never copy a large video into Sonar storage.
import { clampOffset } from './timeline'

export interface VideoHandle {
  kind: string
  getFile(): Promise<File>
  queryPermission?(options: { mode: 'read' }): Promise<PermissionState>
  requestPermission?(options: { mode: 'read' }): Promise<PermissionState>
}
export interface Binding { handle: VideoHandle; offset: number }
export const validRef = (ref: string) => typeof ref === 'string' && ref.length <= 512 && /^[a-z][a-z0-9_-]*:[^\u0000-\u001f]+$/u.test(ref)
export const videoFile = (file: File) => file.size > 0 &&
  (/^video\/(?:mp4|webm|quicktime|ogg|x-m4v|x-matroska)$/i.test(file.type) ||
    (!file.type && /\.(?:mp4|webm|m4v|mov|ogv|mkv)$/iu.test(file.name)))
export function readBinding(value: unknown): Binding | null {
  if (!value || typeof value !== 'object' || !('handle' in value)) return null
  const handle = value.handle as VideoHandle | undefined
  return handle?.kind === 'file' && typeof handle.getFile === 'function'
    ? { handle, offset: clampOffset('offset' in value ? value.offset : 0) } : null
}
let opening: Promise<IDBDatabase> | undefined
function db(): Promise<IDBDatabase> {
  if (opening) return opening
  const p = new Promise<IDBDatabase>((ok, fail) => {
    const req = indexedDB.open('sonar.local-video.v1', 1)
    req.onupgradeneeded = () => req.result.createObjectStore('bindings')
    req.onsuccess = () => {
      const conn = req.result
      conn.onversionchange = () => { conn.close(); opening = undefined }
      ok(conn)
    }
    req.onerror = () => fail(req.error)
    req.onblocked = () => fail(new Error('local database blocked'))
  })
  opening = p
  void p.catch(() => { if (opening === p) opening = undefined })
  return p
}
async function request(mode: IDBTransactionMode, make: (store: IDBObjectStore) => IDBRequest) {
  const database = await db()
  return new Promise<unknown>((ok, fail) => {
    const tx = database.transaction('bindings', mode)
    const req = make(tx.objectStore('bindings'))
    tx.oncomplete = () => ok(req.result)
    tx.onerror = tx.onabort = () => fail(tx.error ?? req.error)
  })
}
export async function savedVideo(ref: string) {
  return validRef(ref) ? readBinding(await request('readonly', s => s.get(ref))) : null
}
export async function saveVideo(ref: string, value: Binding | null) {
  if (!validRef(ref)) throw new Error('bad track')
  await request('readwrite', s => value ? s.put(value, ref) : s.delete(ref))
}
