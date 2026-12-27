import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

const io = vi.hoisted(() => ({ common: vi.fn(async () => {}), track: vi.fn(async () => {}) }))
vi.mock('../lib/api', () => ({ api: { setTrackSound: io.track, setSetting: io.common } }))
vi.mock('../lib/import-scope', () => ({ importScopeEpoch: () => 1 }))
vi.mock('../lib/settings.svelte', () => ({ settings: {
  hasProfileOverride: () => false, profileValueRevision: () => 0, editProfileOverride: () => false,
} }))
vi.mock('../lib/own-sound.svelte', () => ({ ownSound: { mark() {} } }))

const gains = (n: number) => Array<number>(12).fill(n)
const sound = { rate: 1, linked: false, pitch: 1, space: 1, reverb: .16, eq: gains(-2) }
async function setup() {
  const { eq } = await import('./eq.svelte')
  const { tempo } = await import('./tempo.svelte')
  eq.devices.sync('https://example.invalid', 'a', 1, 'usb')
  eq.devices.save('phones', gains(1))
  eq.set(gains(3))
  eq.useSession(true)
  return { eq, tempo }
}

beforeEach(() => {
  vi.resetModules()
  vi.clearAllMocks()
  vi.useFakeTimers()
  vi.stubGlobal('localStorage', { getItem: () => null, setItem: vi.fn() })
})
afterEach(() => { vi.useRealTimers(); vi.unstubAllGlobals() })

describe('Y06 · трек, сессия, выход и общая кривая', () => {
  it('снятие слоя трека и правки сессии не меняют настройки трека при записи его скорости', async () => {
    const { eq, tempo } = await setup()
    tempo.trackChanged('sc:1', sound)
    expect(eq.gains).toEqual(sound.eq)
    eq.useTrackEq(false)
    expect(eq.gains).toEqual(gains(3))
    eq.set(gains(4))
    eq.save()
    expect(eq.session).toEqual(gains(4))
    expect(eq.dirty).toBe(false)
    tempo.setRate(1.2)
    vi.advanceTimersByTime(300)
    expect(io.track).toHaveBeenCalledExactlyOnceWith('sc:1', { ...sound, rate: 1.2 })
    expect(io.common).not.toHaveBeenCalled()
    eq.useTrackEq(true)
    expect(eq.gains).toEqual(sound.eq)
    tempo.trackChanged('sc:2', null)
    expect(eq.gains).toEqual(gains(4))
    eq.useSession(false)
    expect(eq.gains).toEqual(gains(1))
    eq.devices.select(null)
    expect(eq.gains).toEqual(gains(0))
  })

  it('запись на каждом уровне не меняет скрытые кривые', async () => {
    const { eq, tempo } = await setup()
    tempo.trackChanged('sc:1', sound)
    eq.set(gains(6))
    eq.save()
    eq.useSession(false)
    expect(eq.gains).toEqual(gains(6))
    eq.useTrackEq(false)
    eq.set(gains(7))
    eq.save()
    expect(eq.devices.gains).toEqual(gains(7))
    eq.devices.select(null)
    eq.set(gains(8))
    eq.save()
    expect(io.common).toHaveBeenCalledExactlyOnceWith('audio.eq', gains(8))
    eq.useTrackEq(true)
    expect(eq.gains).toEqual(gains(6))
    tempo.trackChanged(null)
    expect(io.track).toHaveBeenCalledExactlyOnceWith('sc:1', { ...sound, eq: gains(6) })
    expect(eq.gains).toEqual(gains(8))
  })

  it('при смене выхода сессия продолжается, при смене владельца и повторном входе очищается', async () => {
    const { eq } = await setup()
    eq.devices.sync('https://example.invalid', 'a', 1, 'aux')
    expect(eq.gains).toEqual(gains(3))
    eq.devices.sync('https://example.invalid', 'a', 2, 'aux')
    expect(eq.gains).toEqual(gains(0))
    eq.set(gains(5))
    eq.useSession(true)
    eq.devices.sync('https://example.invalid', 'b', 2, 'aux')
    expect(eq.gains).toEqual(gains(0))
    expect(eq.session).toBeNull()
    expect(io.common).not.toHaveBeenCalled()
    expect(io.track).not.toHaveBeenCalled()
  })

  it('трек без своей кривой наследует сессию и не сохраняет её при изменении скорости', async () => {
    const { eq, tempo } = await setup()
    tempo.trackChanged('sc:1', { ...sound, eq: null })
    expect(eq.trackActive).toBe(false)
    expect(eq.gains).toEqual(gains(3))
    tempo.setRate(1.1)
    vi.advanceTimersByTime(300)
    expect(io.track).toHaveBeenCalledExactlyOnceWith('sc:1', { ...sound, eq: null, rate: 1.1 })
    eq.useSession(false)
    expect(eq.gains).toEqual(gains(1))
  })
})
