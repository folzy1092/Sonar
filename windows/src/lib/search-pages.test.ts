import { expect, it, vi } from 'vitest'
import { appendUnique, emptyItems, readPage, requests, withTimeout } from './search-pages'

it('SC, Яндекс и Spotify имеют отдельные курсоры, остальные сервисы сохраняют два исходных запроса', () => {
  const jobs = requests(['sc', 'ym', 'sp', 'yt'])
  for (const src of ['sc', 'ym', 'sp']) {
    expect(jobs.filter(r => r.src === src).map(r => r.kind)).toEqual(['tracks', 'artists', 'albums', 'playlists'])
  }
  expect(jobs.filter(r => r.src === 'yt').map(r => r.kind)).toEqual(['tracks', 'more'])
})

it('проходит пустую страницу и останавливается при повторе курсора', async () => {
  const calls: number[] = []
  const page = await readPage('tracks', 30, async cursor => {
    calls.push(cursor)
    return { items: emptyItems(), exhausted: false, nextCursor: 60 }
  })
  expect(calls).toEqual([30, 60])
  expect(page.nextCursor).toBeNull()
  expect(page.exhausted).toBe(true)
  expect(appendUnique([{ ref: 'a' }], [{ ref: 'b' }, { ref: 'a' }, { ref: 'b' }])).toEqual([{ ref: 'a' }, { ref: 'b' }])
})

it('таймаут освобождает повтор', async () => {
  vi.useFakeTimers()
  try {
    const result = expect(withTimeout(new Promise(() => {}))).rejects.toThrow('timeout')
    await vi.advanceTimersByTimeAsync(15000)
    await result
  } finally { vi.useRealTimers() }
})
