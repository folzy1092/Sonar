import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

const io = vi.hoisted(() => ({
  epoch: 0, rev: 0, overlaid: false,
  base: { rate: 1, pitch: 0, keep: true, linked: false, reverb: .35, reverbOn: false },
  set: vi.fn(), edit: vi.fn(), track: vi.fn(),
}))
vi.mock('../lib/api', () => ({ api: {
  getSetting: async () => null, setSetting: io.set,
  setTrackSound: io.track, trackSound: async () => null,
} }))
vi.mock('../lib/import-scope', () => ({ importScopeEpoch: () => io.epoch }))
vi.mock('../lib/settings.svelte', () => ({ settings: {
  hasProfileOverride: (key: string) => key === 'player.tempo' && io.overlaid,
  profileValueRevision: (key: string) => key === 'player.tempo' ? io.rev : 0,
  normalValue: (key: string) => key === 'player.tempo' ? io.base : undefined,
  editProfileOverride: io.edit,
} }))
vi.mock('./eq.svelte', () => ({ eq: { saved: [], useTrack() {}, useGlobal() {} } }))
vi.mock('../lib/own-sound.svelte', () => ({ ownSound: { load: async () => {}, mark() {} } }))

beforeEach(() => {
  vi.resetModules(); vi.useFakeTimers(); vi.clearAllMocks()
  io.epoch = 0; io.rev = 0; io.overlaid = false
  io.set.mockResolvedValue(undefined); io.track.mockResolvedValue(undefined)
  io.edit.mockImplementation(() => io.overlaid)
})
afterEach(() => { vi.useRealTimers() })

describe('tempo writes and local profiles', () => {
  it('uses the specific manual field over the ordinary baseline, not other values from the imported sound', async () => {
    const { tempo } = await import('./tempo.svelte')
    io.overlaid = true
    tempo.rate = 1.65; tempo.linked = false; tempo.reverbOn = true; tempo.space = 9
    tempo.setPitch(3)
    tempo.rate = 1.8 // different runtime state before the debounce settles
    vi.advanceTimersByTime(260)
    expect(io.edit).toHaveBeenCalledExactlyOnceWith('player.tempo', { ...io.base, pitch: 3 })
    expect(io.set).not.toHaveBeenCalled(); expect(io.track).not.toHaveBeenCalled()
  })

  it('drops queued playback changes after same-user relogin or a newer profile for that setting', async () => {
    const { tempo } = await import('./tempo.svelte')
    tempo.setRate(1.25)
    io.epoch += 2
    vi.advanceTimersByTime(260)
    tempo.setRate(1.28)
    io.rev++
    vi.advanceTimersByTime(260)
    expect(io.set).not.toHaveBeenCalled(); expect(io.edit).not.toHaveBeenCalled(); expect(io.track).not.toHaveBeenCalled()
  })

  it('flushes the prior track with its own captured sound before changing owner', async () => {
    const { tempo } = await import('./tempo.svelte')
    tempo.trackChanged('sc:42')
    tempo.setPerTrack(true)
    tempo.setRate(1.22)
    tempo.rate = 1.8
    tempo.trackChanged('sc:43')
    vi.advanceTimersByTime(260)
    expect(io.track).toHaveBeenCalledExactlyOnceWith('sc:42', expect.objectContaining({ rate: 1.22 }))
    expect(io.set).not.toHaveBeenCalled(); expect(io.edit).not.toHaveBeenCalled()
  })
})
