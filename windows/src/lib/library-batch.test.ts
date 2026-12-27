import { expect, it, vi } from 'vitest'
import type { Track } from './api'
import { applyRow, batchIdentity, batchRows, previewRow, retryable, type BatchPort } from './library-batch'

const a = {ref:'sc:1',available:true,item_id:'k1',title:'Север'} as Track & {item_id:string}
const [row] = batchRows([a])
const current = () => true

function port(): BatchPort {
  return {
    trackMoods:async()=>['party'],
    setTrackMoods:vi.fn(async (_ref:string,keys:string[])=>keys),
    trackSources:async()=>({services:['sc','ym'],pinned:null}),
    setTrackSource:vi.fn(async()=>{}),
    trackAudioStorage:async()=>'online',
    downloadsRemove:vi.fn(async()=>{}),
    downloadTracks:vi.fn(async()=>1)
  }
}

it('N04 · повторы видны в счётчике, одна правка на запись, выбор привязан к вхождениям', () => {
  const copy = {...a,item_id:'k2'}
  expect(batchRows([a,copy,{...a,ref:'ym:1'}]).map(r=>r.count)).toEqual([2,1])
  expect(batchIdentity([a,copy])).not.toEqual(batchIdentity([copy,a]))
  expect(batchIdentity([a])).not.toEqual(batchIdentity([{...a,ref:'sc:2'}]))
})

it('N04 · не затирает чужую правку и не переносит результат в другую сессию', async () => {
  const api = port()
  const task = {kind:'tag',tag:'run',add:true} as const
  const preview = await previewRow(api,row,task)
  expect(api.setTrackMoods).not.toHaveBeenCalled()
  expect(preview.moods).toEqual(['run','party'])
  api.trackMoods=async()=>['night']
  expect(await applyRow(api,preview,task,current)).toBe('changed')
  let live = true
  api.trackMoods=async()=>{live=false;return ['party']}
  expect(await applyRow(api,preview,task,()=>live)).toBe('changed')
  expect(api.setTrackMoods).not.toHaveBeenCalled()
  expect(await applyRow(api,preview,task,current)).toBe('done')
  expect(api.setTrackMoods).toHaveBeenCalledExactlyOnceWith('sc:1',['run','party'])
  expect(retryable('done')).toBe(false)
  expect(retryable('failed')).toBe(true)
})

it('N04 · снимает один тег, неизвестные будущие теги не пропадают',async()=>{
  const api = port()
  const task = {kind:'tag',tag:'party',add:false} as const
  const preview = await previewRow(api,row,task)
  expect(preview.moods).toEqual([])
  api.trackMoods=async()=>['party','future']
  expect(await applyRow(api,preview,task,current)).toBe('changed')
  expect(api.setTrackMoods).not.toHaveBeenCalled()
})

it('N04 · не закрепляет пропавший источник, не принимает очередь загрузки за готовую копию',async()=>{
  const api = port()
  const change = {kind:'source',target:'ym'} as const
  const source = await previewRow(api,row,change)
  expect(source.state).toBe('ready')
  api.trackSources=async()=>({services:['sc'],pinned:null})
  expect(await applyRow(api,source,change,current)).toBe('changed')
  expect(api.setTrackSource).not.toHaveBeenCalled()
  const save = {kind:'save'} as const
  const preview = await previewRow(api,row,save)
  expect(await applyRow(api,preview,save,current)).toBe('queued')
  api.trackAudioStorage=async()=>'downloaded'
  expect((await previewRow(api,row,save)).state).toBe('same')
  const drop = {kind:'drop'} as const
  expect(await applyRow(api,await previewRow(api,row,drop),drop,current)).toBe('failed')
})

it('N08 · закреплённый, исходный и недоступный сервисы не считаются новыми кандидатами',async()=>{
  const api = port()
  const task = {kind:'repair'} as const
  api.trackSources=async()=>({services:['sc','ym','local'],pinned:'ym'})
  expect((await previewRow(api,row,task)).state).toBe('missing')
  api.trackSources=async()=>({services:['sc','ym'],pinned:null})
  const preview = await previewRow(api,row,task)
  expect(preview.target).toBe('ym')
  expect(api.setTrackSource).not.toHaveBeenCalled()
  api.trackSources=async()=>({services:['sc'],pinned:null})
  expect(await applyRow(api,preview,task,current)).toBe('changed')
  expect(api.setTrackSource).not.toHaveBeenCalled()
  api.trackSources=async()=>({services:['sc','ym'],pinned:null})
  expect(await applyRow(api,preview,task,current)).toBe('done')
  expect(api.setTrackSource).toHaveBeenCalledExactlyOnceWith('sc:1','ym')
})
