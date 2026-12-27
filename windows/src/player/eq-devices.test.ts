import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { EqDevices } from './eq-devices.svelte'

const saved = new Map<string, string>()
const sink = 'synthetic-output'
const gains = (n: number) => Array<number>(12).fill(n)
const server = 'https://example.invalid'

beforeEach(() => {
  saved.clear()
  vi.stubGlobal('localStorage', {
    getItem: (k: string) => saved.get(k) ?? null,
    setItem: (k: string, value: string) => { saved.set(k, value) },
  })
})
afterEach(() => vi.unstubAllGlobals())

describe('Y04 · локальные профили', () => {
  it('сохраняет выбор вручную, без согласия не хранит идентификатор выхода', () => {
    const p = new EqDevices(() => {})
    p.sync(server, 'a', 1, sink)
    const g = gains(2)
    expect(p.save('phones', g)).toBe(true)
    g.fill(0)
    expect(p.gains).toEqual(gains(2))
    expect(JSON.stringify([...saved])).not.toContain(sink)
    p.sync(server, 'a', 1, 'other')
    expect(p.active).toBeNull()
    p.sync(server, 'a', 1, sink)
    expect(p.active).toBeNull()
    expect(p.has('phones')).toBe(true)
  })

  it('возвращает только согласованные профили на подтверждённых выходах одного владельца', () => {
    const p = new EqDevices(() => {})
    p.sync(server, 'a', 1, sink)
    p.save('phones', gains(1))
    expect(p.link('phones')).toBe(true)
    p.sync(server, 'a', 1, 'usb')
    p.save('speaker', gains(-2))
    p.link('speaker')
    p.sync(server, 'a', 1, null)
    p.save('car', gains(3))
    p.sync(server, 'a', 1, sink)
    expect(p.gains).toEqual(gains(1))
    p.sync(server, 'b', 2, sink)
    expect(p.gains).toBeUndefined()
    expect(p.has('phones')).toBe(false)
    p.sync('https://another.invalid', 'a', 3, sink)
    expect(p.gains).toBeUndefined()
    const restored = new EqDevices(() => {})
    restored.sync(server, 'a', 4, 'usb')
    expect(restored.gains).toEqual(gains(-2))
    expect(restored.link(null)).toBe(true)
    expect(restored.linkedCount).toBe(1)
    restored.unlinkAll()
    restored.sync(server, 'a', 4, sink)
    expect(restored.active).toBeNull()
    restored.select('car')
    expect(restored.gains).toEqual(gains(3))
  })

  it.each(['', null, 'default', 'communications'])('не привязывает неопределённый маршрут %s', id => {
    const p = new EqDevices(() => {})
    p.sync('', 'local', 1, id)
    expect(p.save('speaker', gains(.5))).toBe(true)
    expect(p.link('speaker')).toBe(false)
    expect(p.canLink).toBe(false)
  })

  it('ошибка хранения или повреждённый профиль не включают другую кривую', () => {
    const p = new EqDevices(() => {})
    p.sync(server, null, 1, sink)
    expect(p.save('car', gains(2))).toBe(false)
    p.sync(server, 'a', 2, sink)
    expect(p.save('speaker', gains(13))).toBe(false)
    expect(p.save('phones', [1])).toBe(false)
    expect(p.save('car', gains(2))).toBe(true)
    const key = [...saved.keys()][0]
    vi.spyOn(localStorage, 'setItem').mockImplementation(() => { throw new Error('full') })
    expect(p.save('car', gains(-2))).toBe(false)
    expect(p.gains).toEqual(gains(2))
    saved.set(key, JSON.stringify({ curves: { car: [999] }, links: [[sink, 'car']] }))
    p.sync(server, 'a', 3, sink)
    expect(p.active).toBeNull()
    expect(p.has('car')).toBe(false)
  })
})
