import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

vi.mock('./offline.svelte', () => ({ offline: { on: false } }))
vi.mock('@tauri-apps/api/core', () => ({ invoke: vi.fn() }))

const { RemoteFlags, REFRESH_EVERY_MS, isOff, nextChange, normalizeState } = await import('./remote-flags.svelte')
type Driver = ConstructorParameters<typeof RemoteFlags>[0]

const T0 = 1_800_000_000_000
const MIN = 60_000
const HOUR = 60 * MIN

type Wire = { revision: number; expires_at: number; off: Record<string, number> }
const wire = (until: number | null, expires = T0 + 72 * HOUR, revision = 5): Wire => ({
  revision,
  expires_at: expires,
  off: until === null ? {} : { blend: until },
})

function harness(initial: Wire = wire(null), refreshed: Wire[] = []) {
  const calls = { state: 0, refresh: 0 }
  const queue = [...refreshed]
  let last = initial
  let offline = false
  let failRefresh = false
  const driver: Driver = {
    now: () => Date.now(),
    offline: () => offline,
    state: async () => {
      calls.state++
      return initial
    },
    refresh: async () => {
      calls.refresh++
      if (failRefresh) throw new Error('network')
      last = queue.shift() ?? last
      return last
    },
  }
  const flags = new RemoteFlags(driver)
  return {
    flags,
    calls,
    setOffline: (v: boolean) => void (offline = v),
    failRefresh: (v: boolean) => void (failRefresh = v),
  }
}

beforeEach(() => {
  vi.useFakeTimers()
  vi.setSystemTime(T0)
  vi.spyOn(console, 'warn').mockImplementation(() => {})
})
afterEach(() => {
  vi.useRealTimers()
  vi.restoreAllMocks()
})

describe('правило выключения', () => {
  it('выключена, пока документ не просрочен и срок флага не вышел', () => {
    const s = normalizeState(wire(T0 + HOUR, T0 + 2 * HOUR))
    expect(isOff(s, 'blend', T0)).toBe(true)
    expect(isOff(s, 'blend', T0 + HOUR - 1)).toBe(true)
    expect(isOff(s, 'blend', T0 + HOUR)).toBe(false)
  })
  it('просроченный документ ничего не выключает, даже если until дальше', () => {
    const s = normalizeState(wire(T0 + 10 * HOUR, T0 + HOUR))
    expect(isOff(s, 'blend', T0 + HOUR - 1)).toBe(true)
    expect(isOff(s, 'blend', T0 + HOUR)).toBe(false)
  })
  it('нет флага или чужая форма ответа — функция работает', () => {
    expect(isOff(normalizeState(wire(null)), 'blend', T0)).toBe(false)
    expect(isOff(normalizeState(wire(T0 + HOUR)), 'other', T0)).toBe(false)
    expect(isOff(normalizeState(wire(T0 + HOUR)), 'toString', T0)).toBe(false)
    for (const junk of [null, 'x', 5, {}, { revision: 1, expires_at: 'x', off: {} }, { revision: 1, expires_at: T0, off: null }]) {
      expect(normalizeState(junk)).toEqual({ revision: 0, expires_at: 0, off: {} })
    }
    expect(normalizeState({ revision: 1, expires_at: T0 + HOUR, off: { blend: 'x', ok: T0 } }).off).toEqual({ ok: T0 })
  })
  it('ближайшая смена — меньшее из срока документа и until, уже прошедшее не считается', () => {
    const s = normalizeState({ revision: 1, expires_at: T0 + 5 * HOUR, off: { a: T0 + 2 * HOUR, b: T0 - 1 } })
    expect(nextChange(s, T0)).toBe(T0 + 2 * HOUR)
    expect(nextChange(s, T0 + 2 * HOUR)).toBe(T0 + 5 * HOUR)
    expect(nextChange(s, T0 + 5 * HOUR)).toBeNull()
  })
})

describe('расписание запросов', () => {
  it('при запуске читает сохранённое, затем один раз спрашивает сервер', async () => {
    const h = harness(wire(T0 + HOUR))
    await h.flags.start()
    expect(h.calls).toEqual({ state: 1, refresh: 1 })
    expect(h.flags.off('blend')).toBe(true)
    await h.flags.start()
    expect(h.calls).toEqual({ state: 1, refresh: 1 })
    h.flags.stop()
  })
  it('дальше не чаще раза в 30 минут', async () => {
    const h = harness()
    await h.flags.start()
    await vi.advanceTimersByTimeAsync(REFRESH_EVERY_MS - 1)
    expect(h.calls.refresh).toBe(1)
    await vi.advanceTimersByTimeAsync(1)
    expect(h.calls.refresh).toBe(2)
    // возврат из офлайна раньше срока запрос не вызывает
    await vi.advanceTimersByTimeAsync(10 * MIN)
    await h.flags.notifyOnline()
    expect(h.calls.refresh).toBe(2)
    await vi.advanceTimersByTimeAsync(REFRESH_EVERY_MS)
    expect(h.calls.refresh).toBe(3)
    h.flags.stop()
  })
  it('в офлайне не уходит ни одного запроса, при возврате в сеть — сразу', async () => {
    const h = harness()
    h.setOffline(true)
    await h.flags.start()
    await vi.advanceTimersByTimeAsync(3 * REFRESH_EVERY_MS)
    await h.flags.notifyOnline()
    expect(h.calls.refresh).toBe(0)
    expect(h.calls.state).toBe(1)
    h.setOffline(false)
    await h.flags.notifyOnline()
    expect(h.calls.refresh).toBe(1)
    h.flags.stop()
  })
  it('ушли в офлайн между запусками таймера — этот запуск пропущен', async () => {
    const h = harness()
    await h.flags.start()
    h.setOffline(true)
    await vi.advanceTimersByTimeAsync(2 * REFRESH_EVERY_MS)
    expect(h.calls.refresh).toBe(1)
    h.flags.stop()
  })
  it('сбой запроса оставляет прежнее состояние и не роняет расписание', async () => {
    const h = harness(wire(T0 + 10 * HOUR))
    h.failRefresh(true)
    await h.flags.start()
    expect(h.flags.off('blend')).toBe(true)
    h.failRefresh(false)
    await vi.advanceTimersByTimeAsync(REFRESH_EVERY_MS)
    expect(h.calls.refresh).toBe(2)
    expect(h.flags.off('blend')).toBe(true)
    h.flags.stop()
  })
  it('сбой чтения сохранённого не мешает запросу', async () => {
    const calls = { refresh: 0 }
    const flags = new RemoteFlags({
      now: () => Date.now(),
      offline: () => false,
      state: async () => {
        throw new Error('нет файла')
      },
      refresh: async () => (calls.refresh++, wire(T0 + HOUR)),
    })
    await flags.start()
    expect(calls.refresh).toBe(1)
    expect(flags.off('blend')).toBe(true)
    flags.stop()
  })
})

describe('истечение и возврат функции', () => {
  it('до until выключено, после — работает, без запросов', async () => {
    const h = harness(wire(T0 + HOUR, T0 + 10 * HOUR))
    await h.flags.start()
    expect(h.flags.off('blend')).toBe(true)
    await vi.advanceTimersByTimeAsync(HOUR - 1)
    expect(h.flags.off('blend')).toBe(true)
    await vi.advanceTimersByTimeAsync(1)
    expect(h.flags.off('blend')).toBe(false)
    h.flags.stop()
  })
  it('срок документа выходит раньше until — функция возвращается по expires_at', async () => {
    const h = harness(wire(T0 + 100 * HOUR, T0 + HOUR))
    h.setOffline(true)
    await h.flags.start()
    expect(h.flags.off('blend')).toBe(true)
    await vi.advanceTimersByTimeAsync(HOUR)
    expect(h.flags.off('blend')).toBe(false)
    h.flags.stop()
  })
  it('возврат функции сервером: новая ревизия без флага включает её сразу', async () => {
    const h = harness(wire(T0 + 10 * HOUR), [wire(null, T0 + 72 * HOUR, 6)])
    h.setOffline(true)
    await h.flags.start()
    expect(h.flags.off('blend')).toBe(true)
    h.setOffline(false)
    await h.flags.notifyOnline()
    expect(h.flags.off('blend')).toBe(false)
    h.flags.stop()
  })
  it('новый документ с флагом выключает функцию и переставляет таймер', async () => {
    const h = harness(wire(null), [wire(null), wire(T0 + 61 * MIN, T0 + 72 * HOUR, 6)])
    await h.flags.start()
    expect(h.flags.off('blend')).toBe(false)
    await vi.advanceTimersByTimeAsync(REFRESH_EVERY_MS)
    expect(h.flags.off('blend')).toBe(true)
    await vi.advanceTimersByTimeAsync(31 * MIN - 1)
    expect(h.flags.off('blend')).toBe(true)
    await vi.advanceTimersByTimeAsync(1)
    expect(h.flags.off('blend')).toBe(false)
    h.flags.stop()
  })
})
