import { describe, expect, it, vi } from 'vitest'
import { isRefreshKey, refreshOnce } from './page-refresh'

const key = (k: string, mods: Partial<Record<'ctrlKey' | 'altKey' | 'metaKey' | 'shiftKey' | 'repeat', boolean>> = {}) => ({
  key: k,
  ctrlKey: false,
  altKey: false,
  metaKey: false,
  shiftKey: false,
  repeat: false,
  ...mods,
})

describe('page-refresh', () => {
  it('F5 — обновить, Ctrl+R и F5 с модификаторами — нет', () => {
    expect(isRefreshKey(key('F5'))).toBe(true)
    expect(isRefreshKey(key('F5', { ctrlKey: true }))).toBe(false)
    expect(isRefreshKey(key('F5', { shiftKey: true }))).toBe(false)
    expect(isRefreshKey(key('F5', { repeat: true }))).toBe(false)
    expect(isRefreshKey(key('r', { ctrlKey: true }))).toBe(false)
    expect(isRefreshKey(key('F4'))).toBe(false)
  })

  it('одно обновление за раз, флаг снимается и после ошибки', async () => {
    const gate = { busy: false, blocked: false }
    let release!: () => void
    const run = vi.fn(() => new Promise<void>((r) => (release = r)))
    const first = refreshOnce(gate, run, () => {})
    expect(gate.busy).toBe(true)
    expect(await refreshOnce(gate, run, () => {})).toBe('skipped')
    release()
    expect(await first).toBe('done')
    expect(gate.busy).toBe(false)
    expect(run).toHaveBeenCalledTimes(1)

    const onError = vi.fn()
    expect(await refreshOnce(gate, () => Promise.reject(new Error('сеть')), onError)).toBe('failed')
    expect(onError).toHaveBeenCalledOnce()
    expect(gate.busy).toBe(false)
  })

  it('в офлайне — ни запроса', async () => {
    const run = vi.fn(async () => {})
    expect(await refreshOnce({ busy: false, blocked: true }, run, () => {})).toBe('skipped')
    expect(run).not.toHaveBeenCalled()
  })
})
