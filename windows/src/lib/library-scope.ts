// Запросы принадлежат одной сессии, но уже показанная библиотека — пользователю.
// Переход A → B → A отменяет запросы A. Повторное подтверждение A не очищает экран.
import { importScopeEpoch, invalidateImportScope, onImportScopeChange } from './import-scope'

let ownerRevision = 0

export function accountScopeChanged(differentOwner: boolean) {
  if (differentOwner) ownerRevision++
  invalidateImportScope()
}

export function onLibraryScopeChange(notify: (differentOwner: boolean) => void) {
  let previous = ownerRevision
  return onImportScopeChange(() => {
    const changed = previous !== ownerRevision
    previous = ownerRevision
    notify(changed)
  })
}

export function captureLibraryScope() {
  const epoch = importScopeEpoch()
  return () => epoch === importScopeEpoch()
}
