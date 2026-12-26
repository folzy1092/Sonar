import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { compatible, sendPlayback, receivePlayback, type Offer } from './playback-transfer'
import type { Track, StreamUrl } from './api'

const track:Track = {ref:'sc:42',title:'Test',artist:'A',artists:[],album:null,duration_ms:80000,explicit:false,cover_url:null,url:null,available:true}
const stream:StreamUrl = {kind:'file',url:'blob:test',quality:'wav',via:null,source:null}
const offer:Offer = {id:'a', phase:'offered', remaining_ms:60000, track, position_ms:11000}
const ok = () => true
const base = {valid:ok,sameAccount:ok}
const ready = {...offer,phase:'ready' as const,remaining_ms:15000}
const released = {...ready,phase:'released' as const,position_ms:12400}
const playing = {...released,phase:'playing' as const}
const closed = {...offer,phase:'cancelled' as const}

describe('P06 P07',()=>{
  beforeEach(()=>{vi.useFakeTimers()})
  afterEach(()=>{vi.useRealTimers()})

  it('передаёт позицию с момента остановки и не пересылает ссылку или файл',async()=>{
    const resume=vi.fn(), pause=vi.fn(()=>resume)
    const post=vi.fn(async (q:Record<string,unknown>)=>{
      if (q.action==='offer') {
        expect(q.track).not.toHaveProperty('url')
        expect(pause).not.toHaveBeenCalled()
        return offer
      }
      if (q.action==='status') return pause.mock.calls.length ? playing : ready
      expect(q).toEqual({action:'release',id:'a',ref:'sc:42',position_ms:12400})
      expect(pause).toHaveBeenCalledOnce()
      return released
    })
    const result=sendPlayback('phone',{...base,post,track,pause,position:vi.fn().mockReturnValueOnce(11000).mockReturnValue(12400)})
    await vi.advanceTimersByTimeAsync(2000)
    expect(await result).toBe('playing')
    expect(resume).not.toHaveBeenCalled()
  })

  it('тайм-аут без согласия оставляет единственный источник',async()=>{
    const pause=vi.fn()
    const result=sendPlayback('phone',{...base,post:async()=>offer,track,pause,position:()=>100})
    await vi.advanceTimersByTimeAsync(65000)
    expect(await result).not.toBe('playing')
    expect(pause).not.toHaveBeenCalled()
  })

  it.each([closed,playing])('потеря ответа release, итог $phase',async final=>{
    const resume=vi.fn()
    const result=sendPlayback('phone',{...base,track,pause:()=>resume,position:()=>11000,post:async q=>{
      if(q.action==='offer')return offer
      if(q.action==='status')return ready
      if(q.action==='release')throw Error()
      return final
    }})
    await vi.advanceTimersByTimeAsync(1500)
    expect(await result).toBe(final.phase)
    expect(resume).toHaveBeenCalledTimes(final.phase==='playing'?0:1)
  })

  it('не останавливает новую деку после смены вхождения или начала Blend',async()=>{
    const pause=vi.fn()
    let valid=true
    const result=sendPlayback('phone',{...base,track,pause,position:()=>12,valid:()=>valid,post:async q=>{
      if(q.action==='offer')return offer
      if(q.action==='cancel')return closed
      valid=false
      return ready
    }})
    await vi.advanceTimersByTimeAsync(1000)
    expect(await result).toBe('cancelled')
    expect(pause).not.toHaveBeenCalled()
  })

  it('отклоняет локальный файл, другую версию, замену и превью до вмешательства в звук',async()=>{
    const start=vi.fn(),stop=vi.fn()
    expect(compatible(track,{...track,explicit:true},stream)).toBe(false)
    expect(compatible(track,track,{...stream,preview:true})).toBe(false)
    expect(compatible(track,track,{...stream,via:{} as NonNullable<StreamUrl['via']>})).toBe(false)
    for (const difference of [{ref:'local:1'},{ref:'ym:42'},{duration_ms:88000},{available:false}]) {
      const received={...track,...difference}
      expect(await receivePlayback(offer,{...base,post:async()=>closed,prepare:async()=>({track:received,stream}),start,stop})).toBe('incompatible')
    }
    expect(start).not.toHaveBeenCalled()
    expect(stop).not.toHaveBeenCalled()
  })

  it('приёмник ждёт освобождения и отвечает после запуска',async()=>{
    const start=vi.fn(async()=>true),stop=vi.fn()
    const result=receivePlayback(offer,{...base,prepare:async()=>({track,stream}),start,stop,post:async q=>{
      if(q.action==='ready')return ready
      if(q.action==='status'){expect(start).not.toHaveBeenCalled();return released}
      expect(start).toHaveBeenCalledOnce()
      return playing
    }})
    await vi.advanceTimersByTimeAsync(1100)
    expect(await result).toBe('playing')
    expect(start).toHaveBeenCalledWith(track,stream,12400,expect.any(Function))
    expect(stop).not.toHaveBeenCalled()
  })

  it('прекращает неподтверждённое воспроизведение до конца срока',async()=>{
    const start=vi.fn(async()=>true),stop=vi.fn()
    const result=receivePlayback(offer,{...base,prepare:async()=>({track,stream}),start,stop,post:async q=>{
      if(q.action==='ready')return ready
      if(q.action==='status')return released
      return new Promise<Offer>(()=>{})
    }})
    await vi.advanceTimersByTimeAsync(15700)
    expect(await result).toBe('failed')
    expect(stop).toHaveBeenCalledOnce()
  })
})
