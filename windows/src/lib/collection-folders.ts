// N01. Имя и ребро дерева синхронизируются независимо. Пустая строка — удалённое имя или корень.
export type FolderRows = Record<string, string>
export type FolderItem = { kind: 'folder' | 'playlist'; id: string; name: string }
export type FolderUndo = { before: FolderRows; after: FolderRows }

const valid = (id: string) => /^[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}$/.test(id)
export const folderName = (value: string) => {
  const name = value.trim()
  return Array.from(name).length <= 120 ? name : ''
}

export function folderTree(rows: FolderRows) {
  const names = new Map<string, string>()
  const parents = new Map<string, string>()
  for (const [key, value] of Object.entries(rows)) {
    if (!key.startsWith('name.') || typeof value !== 'string') continue
    const id = key.slice(5), name = folderName(value)
    if (valid(id) && name) names.set(id, name)
  }
  const resolve = (id: string) => names.has(id) ? id : ''
  for (const id of names.keys()) parents.set(id, resolve(rows['parent.' + id]))
  // Даже при взаимном переносе на разных устройствах все потомки остаются достижимыми.
  // Не сохраняем восстановленное ребро — имя родителя может прийти следующей страницей.
  const done = new Set<string>()
  for (const start of names.keys()) {
    const path = new Map<string, number>()
    let node = start
    while (node && !done.has(node)) {
      const index = path.get(node)
      if (index !== undefined) {
        const first = [...path.keys()].slice(index).reduce((a,b) => a < b ? a : b)
        parents.set(first, '')
        break
      }
      path.set(node, path.size)
      node = parents.get(node) ?? ''
    }
    for (const id of path.keys()) done.add(id)
  }
  const parent = (id: string) => parents.get(id) ?? ''
  const playlist = (id: string) => resolve(rows['playlist.' + id])
  function canMove(item: FolderItem, target: string) {
    if (target && !names.has(target)) return false
    if (item.kind === 'playlist') return playlist(item.id) !== target
    if (!names.has(item.id) || parent(item.id) === target) return false
    // Идём по исходным рёбрам, в том числе при конфликте, разорванном только для показа.
    const seen = new Set<string>()
    for (let id = target; id && !seen.has(id); id = resolve(rows['parent.' + id])) {
      if (id === item.id) return false
      seen.add(id)
    }
    return true
  }
  return { names, resolve, parent, playlist, canMove }
}

export function undoFor(rows: FolderRows, after: FolderRows): FolderUndo {
  return { before: Object.fromEntries(Object.keys(after).map(key => [key, rows[key] ?? ''])), after }
}

export function restoreFolders(rows: FolderRows, undo: FolderUndo): FolderRows | null {
  const tree = folderTree(rows)
  for (const [key, value] of Object.entries(undo.after)) {
    if (rows[key] !== value) return null
    const previous = undo.before[key]
    if (key.startsWith('parent.')) {
      const id = key.slice(7)
      if (previous && !tree.canMove({kind:'folder',id,name:''}, previous)) return null
      if (!tree.names.has(id)) return null
    }
    if (key.startsWith('playlist.') && previous && !tree.names.has(previous)) return null
    if (key.startsWith('name.') && !value && previous) {
      // За время удаления бывший родитель мог сам стать потомком восстановленной папки.
      const id = key.slice(5), target = rows['parent.' + id]
      const seen = new Set([id])
      for (let at = target; at; at = rows['parent.' + at]) {
        if (!tree.names.has(at) || seen.has(at)) return null
        seen.add(at)
      }
    }
  }
  return undo.before
}
