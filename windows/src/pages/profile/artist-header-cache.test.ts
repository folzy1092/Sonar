import { describe, expect, it, vi } from 'vitest'
import type { Artist } from '../../lib/api'
import { ArtistHeaderCache, HEADER_TEMPORARY } from './artist-header-cache'

const header = (ref: string): Artist => ({ref, name: 'Fixture', avatar_url: 'https://fixture.invalid/face', followers:null, url:null})
const tick = () => new Promise(resolve => setTimeout(resolve, 0))

describe('кэш подтверждённых шапок', () => {
  it('один запрос для повторяющихся плиток, разные владельцы и режимы не смешиваются', async () => {
    const read = vi.fn(async (ref: string) => header(ref))
    const cache = new ArtistHeaderCache(read)
    const a=cache.get('a','sca:42','scope-a',true,()=>true)
    const b=cache.get('a','sca:42','scope-a',true,()=>true)
    expect(a).toBe(b)
    expect(await a).toEqual(header('sca:42'))
    await cache.get('b','sca:42','scope-b',true,()=>true)
    await cache.get('a','sca:42','scope-a',false,()=>true)
    expect(read).toHaveBeenCalledTimes(3)
  })
  it('строго один повтор известных временных сбоев, отрицательный TTL', async () => {
    let now=0
    const read=vi.fn().mockRejectedValue(HEADER_TEMPORARY)
    const cache = new ArtistHeaderCache(read,()=>now,async()=>{})
    expect(await cache.get('a','sca:42','scope-a',false,()=>true)).toBeNull()
    expect(read).toHaveBeenCalledTimes(2)
    expect(await cache.get('a','sca:42','scope-a',false,()=>true)).toBeNull()
    expect(read).toHaveBeenCalledTimes(2)
    now=61_000
    read.mockResolvedValue(header('sca:42'))
    expect(await cache.get('a','sca:42','scope-a',false,()=>true)).toEqual(header('sca:42'))
    expect(read).toHaveBeenCalledTimes(3)
  })
  it('успешная онлайн шапка заменяет отрицательный локальный кэш при немедленном офлайне', async () => {
    const read=vi.fn().mockResolvedValueOnce(null).mockResolvedValueOnce(header('sca:42'))
    const cache=new ArtistHeaderCache(read)
    expect(await cache.get('a','sca:42','scope-a',true,()=>true)).toBeNull()
    await cache.get('a','sca:42','scope-a',false,()=>true)
    expect(await cache.get('a','sca:42','scope-a',true,()=>true)).toEqual(header('sca:42'))
    expect(read).toHaveBeenCalledTimes(2)
  })
  it('постоянная ошибка не повторяется, cached-only других источников без online запроса', async () => {
    const read=vi.fn().mockRejectedValue('HTTP 404')
    const cache = new ArtistHeaderCache(read)
    await cache.get('a','sca:42','scope-a',false,()=>true)
    expect(await cache.get('a','yma:42','scope-a',false,()=>true)).toBeNull()
    expect(read).toHaveBeenCalledTimes(1)
    await cache.get('a','yma:42','scope-a',true,()=>true)
    expect(read).toHaveBeenCalledTimes(2)
    expect(read).toHaveBeenLastCalledWith('yma:42',true,'scope-a')
  })
  it('поздний ответ A после перехода к B и повторного входа в A отбрасывается; в новом входе свой кэш', async () => {
    let owner='a-1'
    let resolve!: (value:Artist)=>void
    const read = vi.fn().mockImplementationOnce(()=>new Promise(r=>resolve=r)).mockResolvedValue(header('sca:42'))
    const cache = new ArtistHeaderCache(read)
    const old=cache.get(owner,'sca:42','scope-a1',false,()=>owner==='a-1')
    await tick()
    owner='b';cache.clear()
    owner='a-2'
    const current=cache.get(owner,'sca:42','scope-a2',false,()=>owner==='a-2')
    resolve(header('sca:42'))
    expect(await old).toBeNull()
    expect(await current).toEqual(header('sca:42'))
  })
  it('не больше трех параллельных операций; отложенные после offline не запускаются', async () => {
    let online=true
    const releases: Array<()=>void>=[]
    const read = vi.fn((ref: string)=>new Promise<Artist>(resolve=>releases.push(()=>resolve(header(ref)))))
    const cache=new ArtistHeaderCache(read)
    const calls=Array.from({length:6},(_,i)=>cache.get('owner','sca:'+(i+1),'stamp',false,()=>online))
    await tick()
    expect(read).toHaveBeenCalledTimes(3)
    online=false
    for (const release of releases) release()
    expect(await Promise.all(calls)).toEqual(Array(6).fill(null))
    expect(read).toHaveBeenCalledTimes(3)
  })
})
