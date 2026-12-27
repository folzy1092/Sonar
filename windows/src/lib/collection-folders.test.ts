import { describe, expect, it } from 'vitest'
import { folderTree, restoreFolders, undoFor, type FolderRows } from './collection-folders'

const uuid = (n: number) => 'aa000000-0000-4000-8000-' + String(n).padStart(12,'0')
const [a,b,c,d] = [1,2,3,4].map(uuid)
const names = {['name.'+a]:'А',['name.'+b]:'Б',['name.'+c]:'В',['name.'+d]:'Г'}
const rows = {...names, ['parent.'+b]:a, ['parent.'+c]:b, ['playlist.pl_1']:b}
const item = {kind:'folder' as const,id:a,name:'А'}

describe('N01', () => {
  it('связи переживают переименование и приход имени родителя второй страницей', () => {
    const partial = {...rows, ['name.'+b]:''}
    expect(folderTree(partial).parent(c)).toBe('')
    expect(folderTree(partial).playlist('pl_1')).toBe('')
    const tree = folderTree({...partial,['name.'+b]:'Дорога'})
    expect(tree.parent(c)).toBe(b)
    expect(tree.playlist('pl_1')).toBe(b)
    expect(tree.canMove(item,c)).toBe(false)
    expect(tree.canMove(item,a)).toBe(false)
    expect(tree.canMove(item,d)).toBe(true)
    expect(tree.canMove(item,uuid(20))).toBe(false)
  })

  it('при конкурирующих перемещениях одинаково разрывает цикл без записи исправлений', () => {
    const cycle = Object.freeze({...rows, ['parent.'+a]:c, ['parent.'+d]:d})
    for (const state of [cycle, Object.fromEntries(Object.entries(cycle).reverse())]) {
      const tree = folderTree(state)
      expect([a,b,c,d].map(tree.parent)).toEqual(['',a,b,''])
    }
    expect(cycle['parent.'+a]).toBe(c)
  })

  it('отменяет перемещение после переименования, не затирает более новый перенос', () => {
    const undo = undoFor(rows,{['parent.'+c]:d})
    const next = {...rows,...undo.after, ['name.'+b]:'Другое имя'}
    expect(restoreFolders(next,undo)).toEqual({['parent.'+c]:b})
    expect(restoreFolders({...next,['parent.'+c]:a},undo)).toBeNull()
    expect(restoreFolders({...next,['parent.'+b]:c},undo)).toBeNull()
    expect(restoreFolders({...next,['name.'+b]:''},undo)).toBeNull()
  })

  it('возвращает содержимое удалённой папки в корень, запрещает циклическое восстановление', () => {
    const undo = undoFor(rows,{['name.'+b]:''})
    const next = {...rows,...undo.after}
    expect(folderTree(next).parent(c)).toBe('')
    expect(folderTree({...next,...restoreFolders(next,undo)}).parent(c)).toBe(b)
    expect(restoreFolders({...next,['parent.'+a]:c},undo)).toBeNull()
  })

  it('проверяет глубокое дерево без рекурсии', () => {
    const data: FolderRows = {}
    for (let i = 10000; i; i--) {
      data['name.'+uuid(i)] = String(i)
      data['parent.'+uuid(i)] = uuid(i-1)
    }
    expect(folderTree(data).canMove(item,uuid(10000))).toBe(false)
  })
})
