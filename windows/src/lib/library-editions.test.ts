import { expect, it } from 'vitest'
import type { ListTrack } from './api'
import { workGroups, workTitle, editionPair } from './library-editions'

function row(ref: string, title: string, artist='Север') {
  return {ref, title, artist, item_id:'item-'+ref} as ListTrack
}

it('N05 · отдельные записи оригинала, ремикса, live и ремастера без изменения ссылок и повторов', () => {
  const a = row('sc:1','Поля 1')
  const rows = [a, {...a,item_id:'copy'}, row('ym:1','Поля 1 (Guest Remix)'), row('sp:1','Поля 1 – Live 2024'),
    row('yt:1','Поля 1 (Remastered 2000) [Radio Edit]'), row('sc:2','Поля 2'), row('sc:3','Поля 1','Юг')]
  const before = structuredClone(rows)
  const {groups} = workGroups(rows,new Set())
  expect(groups).toHaveLength(1)
  expect(groups[0].items.map(t=>t.ref)).toEqual(['sc:1','ym:1','sp:1','yt:1'])
  expect(rows).toEqual(before)
  expect(workTitle('Live Forever')).toBe('Live Forever')
  expect(workTitle('Вечер (часть 2)')).toBe('Вечер (часть 2)')
})

it('N05 · исключённая пара не объединяется даже через третью запись при другом порядке', () => {
  const a=row('sc:1','Берег'), b=row('ym:1','Берег (Live)'), c=row('sp:2','Берег (Acoustic)')
  const separate = new Set([editionPair(a.ref,b.ref)])
  for (const rows of [[a,b,c],[c,a,b],[b,c,a]]) {
    const {groups,detached} = workGroups(rows,separate)
    expect(detached).toEqual([[a,b]])
    expect(groups.some(g=>g.items.includes(a)&&g.items.includes(b))).toBe(false)
    expect(workGroups(rows,new Set()).groups[0].items).toEqual(rows)
  }
  expect(workGroups([a,c],separate).detached).toHaveLength(0)
})
