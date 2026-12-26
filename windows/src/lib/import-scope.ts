// Аккаунт не импортирует сам плеер/медиатеку: иначе возникнет цикл модулей.
// Граница синхронна: даже A → B → A за один тик инвалидирует старые ответы.
let invalidate: (() => void) | undefined
export function bindImportScope(clear: () => void) { invalidate = clear }
let epoch = 0
let nativeScope: string | undefined
export function acceptLibraryStamp(scope: string | undefined) { nativeScope = scope }
export function libraryStamp() { return nativeScope }
const observers = new Set<() => void>()
export function importScopeEpoch() { return epoch }
export function onImportScopeChange(cb: () => void) { observers.add(cb); return () => observers.delete(cb) }
export function invalidateImportScope() {
  epoch++
  nativeScope = undefined
  invalidate?.()
  for (const cb of observers) cb()
}
