// Аккаунт не импортирует сам плеер/медиатеку: иначе возникнет цикл модулей.
// Граница синхронна: даже A → B → A за один тик инвалидирует старые ответы.
let invalidate: (() => void) | undefined
export function bindImportScope(clear: () => void) { invalidate = clear }
export function invalidateImportScope() { invalidate?.() }
