// Любимые друга страницами: ответ, пришедший после смены профиля, в нового друга не попадает (FIXES Э5в §1, ревью).
import { describe, expect, it } from 'vitest'
import { LikesPager, type LikesPage } from './likes-pager.svelte'

const pt = (ref: string) => ({ ref, title: ref, artist: 'а', cover_url: null, duration_ms: 1000 })
const deferred = () => {
  let resolve!: (p: LikesPage) => void
  let reject!: (e: unknown) => void
  const promise = new Promise<LikesPage>((res, rej) => ((resolve = res), (reject = rej)))
  return { promise, resolve, reject }
}

describe('LikesPager', () => {
  it('дописывает страницу без повторов и запоминает курсор', async () => {
    const p = new LikesPager()
    const calls: [string, number][] = []
    const fetchPage = async (name: string, after: number): Promise<LikesPage> => {
      calls.push([name, after])
      return { tracks: [pt('sc:1'), pt('sc:2')], next: 50 }
    }
    await p.more('mira', () => [{ ref: 'sc:1' } as never], fetchPage)
    expect(p.extra.map((x) => x.ref)).toEqual(['sc:2'])
    expect(p.next).toBe(50)
    expect(p.busy).toBe(false)
    expect(calls).toEqual([['mira', 1]])
  })

  it('сервер сказал «дальше нет» — done, пока не сменили профиль', async () => {
    const p = new LikesPager()
    expect(p.done).toBe(false)
    // все присланные — уже на экране: показанных меньше счётчика, но страниц больше нет
    await p.more('mira', () => [{ ref: 'sc:1' } as never], async () => ({ tracks: [pt('sc:1')], next: null }))
    expect(p.extra).toEqual([])
    expect(p.done).toBe(true)
    p.reset()
    expect(p.done).toBe(false)
    await p.more('mira', () => [], async () => ({ tracks: [pt('sc:2')], next: 50 }))
    expect(p.done, 'есть следующая страница').toBe(false)
  })

  it('ответ прошлого друга не дописывается в нового, busy сброшен', async () => {
    const p = new LikesPager()
    const slow = deferred()
    const pending = p.more('mira', () => [], () => slow.promise)
    expect(p.busy).toBe(true)
    p.reset() // открыли другого друга
    expect(p.busy).toBe(false)
    expect(p.extra).toEqual([])
    // у нового друга своя загрузка не блокируется старой
    const fast = deferred()
    const second = p.more('kolya', () => [], () => fast.promise)
    expect(p.busy).toBe(true)
    slow.resolve({ tracks: [pt('sc:old')], next: 99 })
    await pending
    expect(p.extra).toEqual([])
    expect(p.next).toBeNull()
    expect(p.done, 'старый ответ не ставит done новому профилю').toBe(false)
    expect(p.busy, 'старый ответ не гасит busy нового запроса').toBe(true)
    fast.resolve({ tracks: [pt('sc:new')], next: null })
    await second
    expect(p.extra.map((x) => x.ref)).toEqual(['sc:new'])
    expect(p.busy).toBe(false)
  })

  it('ошибка устаревшего запроса тихо гасится, актуального — пробрасывается', async () => {
    const p = new LikesPager()
    const old = deferred()
    const pending = p.more('mira', () => [], () => old.promise)
    p.reset()
    old.reject(new Error('network'))
    await expect(pending).resolves.toBeUndefined()
    await expect(p.more('kolya', () => [], async () => Promise.reject(new Error('boom')))).rejects.toThrow('boom')
    expect(p.busy).toBe(false)
  })
})
