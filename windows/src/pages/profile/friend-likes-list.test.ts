import { describe, expect, it, vi } from 'vitest'
import type { PublicTrack } from '../../lib/public-profile'
import { FriendLikesList } from './friend-likes-list.svelte'

const track = (n: number): PublicTrack => ({ ref: 'sc:' + n, title: 'T' + n, artist: 'A', duration_ms: 1000, cover_url: null })
const page = (count: number, next: number | null, ...ids: number[]) => ({ count, next, tracks: ids.map(track) })
const current = () => true

describe('Любимые из профиля друга', () => {
  it('показывает первую порцию и использует курсоры сервера, собирая всю очередь без дублей', async () => {
    const list = new FriendLikesList()
    const read = vi.fn().mockResolvedValueOnce(page(5, 2, 1, 2))
      .mockResolvedValueOnce(page(5, 4, 2, 2, 3)).mockResolvedValueOnce(page(5, null, 4, 5))
    expect(await list.read(read, current)).toBe(true)
    expect(list.tracks.map((t) => t.ref)).toEqual(['sc:1', 'sc:2'])
    expect(await list.read(read, current, true)).toBe(true)
    expect(read.mock.calls.map(([after]) => after)).toEqual([0, 2, 4])
    expect(list.tracks.map((t) => t.ref)).toEqual(['sc:1', 'sc:2', 'sc:3', 'sc:4', 'sc:5'])
  })

  it.each(['Раздел закрыт', 'Такого профиля нет', 'signed_out', 'not_found'])(
    'прячет уже видимые строки при отказе на следующей странице: %s', async (failure) => {
      const list = new FriendLikesList()
      const read = vi.fn().mockResolvedValueOnce(page(4, 2, 1, 2)).mockRejectedValueOnce(failure)
      await list.read(read, current)
      expect(await list.read(read, current, true)).toBe(false)
      expect(list.status).toBe('missing')
      expect(list.tracks).toEqual([])
    },
  )

  it('при выходе и повторном входе старый запрос не меняет ни данные, ни индикатор', async () => {
    const list = new FriendLikesList()
    let resolve!: (p: ReturnType<typeof page>) => void
    const readOld = () => new Promise<ReturnType<typeof page>>((r) => { resolve = r })
    const pending = list.read(readOld, current)
    list.reset()
    await list.read(async () => page(1, null, 9), current)
    resolve(page(1, null, 1))
    expect(await pending).toBe(false)
    expect(list.tracks.map((t) => t.ref)).toEqual(['sc:9'])
    expect(list.busy).toBe(false)
  })

  it('не играет частичную очередь при временной ошибке, не зацикливается на сломанном курсоре', async () => {
    const list = new FriendLikesList()
    const read = vi.fn().mockResolvedValueOnce(page(4, 2, 1, 2))
      .mockResolvedValueOnce(page(4, 2, 1, 2)).mockResolvedValueOnce(page(4, null, 3, 4))
    expect(await list.read(read, current, true)).toBe(false)
    expect(list.status).toBe('ready')
    expect(list.failed).toBe(true)
    expect(list.next).toBe(2)
    expect(await list.read(read, current, true)).toBe(true)
    expect(list.tracks).toHaveLength(4)
  })

  it('плейлист не блокируется бесконечно, если во время чтения друг продолжает добавлять лайки', async () => {
    const list = new FriendLikesList()
    const read = vi.fn().mockResolvedValueOnce(page(4, 2, 1, 2))
      .mockResolvedValueOnce(page(8, 4, 3, 4)).mockResolvedValueOnce(page(8, null, 5, 6, 7, 8))
    expect(await list.read(read, current, true)).toBe(true)
    expect(read).toHaveBeenCalledTimes(2)
    expect(list.tracks).toHaveLength(4)
    expect(list.next).toBe(4)
    expect(await list.read(read, current)).toBe(true)
    expect(list.tracks).toHaveLength(8)
  })
})
