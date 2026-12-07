import { afterEach, describe, expect, it, vi } from 'vitest'
import { keyedDebounce, playlistIdOfSource, readShared, ResendLedger, RESEND_MS, SHARED_KEY, writeShared } from './list-share-live'

const memory = (init?: string) => {
  const m = new Map<string, string>(init ? [[SHARED_KEY, init]] : [])
  return { getItem: (k: string) => m.get(k) ?? null, setItem: (k: string, v: string) => void m.set(k, v), m }
}

describe('list-share-live: множество «расшарено»', () => {
  it('пишет и читает обратно, мусор в памяти — пусто', () => {
    const st = memory()
    writeShared(new Set(['pl_1', 'pl_2']), st)
    expect(readShared(st)).toEqual(['pl_1', 'pl_2'])
    expect(readShared(memory('не json'))).toEqual([])
    expect(readShared(memory('{"a":1}'))).toEqual([])
    expect(readShared(memory('["pl_1", 5, null]'))).toEqual(['pl_1'])
  })

  it('id плейлиста из source', () => {
    expect(playlistIdOfSource('pl:pl_abc')).toBe('pl_abc')
    expect(playlistIdOfSource('pl:')).toBeNull()
    expect(playlistIdOfSource(undefined)).toBeNull()
    expect(playlistIdOfSource('x:1')).toBeNull()
  })
})

describe('list-share-live: debounce на плейлист', () => {
  afterEach(() => vi.useRealTimers())

  it('серия правок — одна отправка через 3 с тишины', () => {
    vi.useFakeTimers()
    const run = vi.fn()
    const d = keyedDebounce(run)
    d.schedule('pl_1')
    vi.advanceTimersByTime(RESEND_MS - 1)
    d.schedule('pl_1')
    vi.advanceTimersByTime(RESEND_MS - 1)
    expect(run).not.toHaveBeenCalled()
    vi.advanceTimersByTime(1)
    expect(run).toHaveBeenCalledTimes(1)
    expect(run).toHaveBeenCalledWith('pl_1')
  })

  it('плейлисты не мешают друг другу, cancel снимает отправку', () => {
    vi.useFakeTimers()
    const run = vi.fn()
    const d = keyedDebounce(run)
    d.schedule('pl_1')
    d.schedule('pl_2')
    d.cancel('pl_1')
    vi.advanceTimersByTime(RESEND_MS)
    expect(run.mock.calls).toEqual([['pl_2']])
  })

  it('cancelAll снимает все отправки', () => {
    vi.useFakeTimers()
    const run = vi.fn()
    const d = keyedDebounce(run)
    d.schedule('pl_1')
    d.schedule('pl_2')
    d.cancelAll()
    vi.advanceTimersByTime(RESEND_MS)
    expect(run).not.toHaveBeenCalled()
  })
})

describe('list-share-live: пропущенное и последние тела', () => {
  it('то же тело, что ушло в прошлый раз, — не шлём; другое — шлём', () => {
    const l = new ResendLedger()
    const body = { kind: 'playlist', name: 'A', tracks: [{ r: 1 }] }
    expect(l.isSame('pl_1', body)).toBe(false)
    l.sent('pl_1', body)
    expect(l.isSame('pl_1', { kind: 'playlist', name: 'A', tracks: [{ r: 1 }] })).toBe(true)
    expect(l.isSame('pl_1', { kind: 'playlist', name: 'B', tracks: [{ r: 1 }] })).toBe(false)
    expect(l.isSame('pl_2', body)).toBe(false)
  })

  it('пропущенное отдаётся один раз и очищается; успешная отправка снимает пропуск', () => {
    const l = new ResendLedger()
    l.defer('pl_1')
    l.defer('pl_2')
    l.defer('pl_1')
    l.sent('pl_2', { a: 1 })
    expect(l.takePending()).toEqual(['pl_1'])
    expect(l.takePending()).toEqual([])
  })

  it('forget и clear забывают и пропуск, и тело', () => {
    const l = new ResendLedger()
    l.defer('pl_1')
    l.sent('pl_2', { a: 1 })
    l.forget('pl_1')
    l.forget('pl_2')
    expect(l.size).toBe(0)
    l.defer('pl_3')
    l.sent('pl_4', { a: 1 })
    l.clear()
    expect(l.size).toBe(0)
    expect(l.isSame('pl_4', { a: 1 })).toBe(false)
    expect(l.takePending()).toEqual([])
  })
})
