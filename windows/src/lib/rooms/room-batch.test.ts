import { expect, it, vi } from 'vitest'
import type { Track } from '../api'
import { batchInput, sendBatch, type BatchAttempt } from './room-batch'

const track=(ref:string,available=true)=>({ref,available} as Track)
const attempt: BatchAttempt = { room:'r_1', request:'batch_1234567890',rev:9,mode:'append',
  refs:Array.from({length:255},(_,i)=>'sc:'+String(i%12+1)) }

it('preserves ordered duplicates and removes local/unavailable rows without sending identifiers',()=>{
  const result=batchInput([track('sc:1'),track('local:/private'),track('sc:1'),track('yt:sample',false),track('ym:2')])
  expect(result).toEqual({refs:['sc:1','sc:1','ym:2'],skipped:2,tooLong:false})
  expect(batchInput(Array.from({length:1001},()=>track('sc:1'))).tooLong).toBe(true)
})
it('stages bounded parts and finishes once, replaying the immutable request',async()=>{
  const post=vi.fn(async(path:string,body:Record<string,unknown>)=>path.endsWith('/part')?{part:body.part,total:body.total}:
    {status:'appended',count:255,room:{id:'r_1'}})
  await sendBatch(attempt,post,()=>true)
  const first=post.mock.calls.slice()
  expect(first.map(c=>c[0])).toEqual(['rooms/r_1/queue/part','rooms/r_1/queue/part','rooms/r_1/queue/part','rooms/r_1/queue/finish'])
  expect(first.slice(0,3).flatMap(c=>c[1].refs)).toEqual(attempt.refs)
  expect(first[3][1]).toEqual({request_id:attempt.request,total:255,mode:'append',rev:9})
  await sendBatch(attempt,post,()=>true)
  expect(post.mock.calls.slice(4)).toEqual(first)
})
it('never finishes after account or room changes mid-transfer',async()=>{
  let active=true
  const post=vi.fn(async(_path:string,body:Record<string,unknown>)=>{
    active=false
    return {part:body.part,total:body.total}
  })
  expect(await sendBatch(attempt,post,()=>active)).toBeNull()
  expect(post).toHaveBeenCalledTimes(1)
})
it('invalid part acknowledgement or oversized input cannot finalize',async()=>{
  const post=vi.fn(async()=>({part:0,total:2}))
  await expect(sendBatch(attempt,post,()=>true)).rejects.toThrow('queue_incomplete')
  await expect(sendBatch({...attempt,refs:Array(1001).fill('sc:1')},post,()=>true)).rejects.toThrow('bad_queue')
  expect(post).toHaveBeenCalledTimes(1)
})
