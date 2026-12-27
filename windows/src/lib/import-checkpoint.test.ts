import { expect, it } from 'vitest'
import { restoreImport, type Draft } from './import-checkpoint'
import type { Track } from './api'

function data(n = 151): Draft {
  const tracks = Array.from({length:n}, (_, i) => ({ref:'sc:'+i%7, title:'Song '+i, artist:'Name'} as Track))
  return { id:'A', head:{ service:'sc', source:'scpl:1', album:false, total:n, title:'A', owner:'', cover_url:null },
    tracks, rows:tracks.map((track, index) => [{index, status:'found', track}, index === 49 ? tracks[100] : null]) }
}

it('после обрыва восстанавливает целые страницы, включая ручную замену второго вхождения', () => {
  const d = data()
  d.rows.splice(84, 1)
  d.rows.reverse()
  const {state,changed} = restoreImport(d, d.head, d.tracks)
  expect(changed).toBe(false)
  expect(state.steps.filter(Boolean)).toHaveLength(50)
  expect(state.manual?.[49]).toBe(d.tracks[100])
  expect(state.manual?.[0]).toBeUndefined()
})

it('перестановка, новая версия, вставка и удаление сбрасывают подбор с изменившейся страницы', () => {
  const d = data()
  for (const mode of ['move','edit','insert','delete']) {
    const tracks = [...d.tracks]
    if (mode === 'move') [tracks[63],tracks[64]] = [tracks[64],tracks[63]]
    if (mode === 'edit') tracks[63] = {...tracks[63], title:'Song (live)'}
    if (mode === 'insert') tracks.splice(63,0,tracks[1])
    if (mode === 'delete') tracks.splice(63,1)
    const {state,changed} = restoreImport(d,d.head,tracks)
    expect(changed).toBe(true)
    expect(state.tracks).toEqual(tracks)
    expect(state.steps.filter(Boolean)).toHaveLength(50)
  }
  expect(restoreImport(d,d.head,d.tracks).state.steps.filter(Boolean)).toHaveLength(151)
  expect(restoreImport(d,{...d.head,source:'new'},d.tracks).state.steps.filter(Boolean)).toHaveLength(0)
})

it('ручное решение на неполной странице сохраняется только у исходной строки', () => {
  const d = data()
  d.rows.splice(34, 1)
  const original = restoreImport(d,d.head,d.tracks)
  expect(original.state.manual?.[49]).toBe(d.tracks[100])
  const next = [...d.tracks]
  next[49] = next[1]
  expect(restoreImport(d,d.head,next).state.manual?.[49]).toBeUndefined()
})
