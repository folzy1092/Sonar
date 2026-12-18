import { describe, expect, it, vi } from 'vitest'
import { clampOffset, syncLocalVideo, videoFrame, type Frame } from './timeline'
import { readBinding, validRef, videoFile } from './storage'

const base: Frame = { visible: true, playing: true, duration: 10, currentTime: 2, positionMs: 2000, rate: 1.25, offset: 0 }
describe('Local video follows the audio, never the other way round', () => {
  it('only resynchronizes an audible clock change; pause uses the accurate frame', () => {
    expect(videoFrame({ ...base, currentTime: 2.1 }).seek).toBe(false)
    expect(videoFrame({ ...base, currentTime: 2.1, playing: false })).toMatchObject({ play: false, seek: true, at: 2 })
    expect(videoFrame({ ...base, positionMs: 7500 })).toMatchObject({ play: true, seek: true, at: 7.5, rate: 1.25 })
  })
  it('positive skips the intro; negative holds the normal background; short clip ends then restarts on repeat', () => {
    expect(videoFrame({ ...base, offset: 1 }).at).toBe(3)
    expect(videoFrame({ ...base, offset: -3 })).toMatchObject({ play: false, show: false })
    expect(videoFrame({ ...base, positionMs: 10_010 })).toMatchObject({ play: false, show: false })
    expect(videoFrame({ ...base, currentTime: 10, positionMs: 0 })).toMatchObject({ play: true, seek: true, at: 0 })
    expect(videoFrame({ ...base, visible: false })).toMatchObject({ play: false, show: false })
    expect(videoFrame({ ...base, duration: NaN }).show).toBe(false)
  })
  it('never unmutes even if play was rejected, never touches any audio player', async () => {
    const fail = vi.fn(), element = { muted: false, defaultMuted: false, volume: 1, paused: true, currentTime: 0, playbackRate: 1,
      play: vi.fn().mockRejectedValue(new Error('unsupported')), pause: vi.fn() }
    syncLocalVideo(element as unknown as HTMLVideoElement, { ...base, currentTime: 0 }, fail)
    expect(element).toMatchObject({ muted: true, defaultMuted: true, volume: 0, currentTime: 2, playbackRate: 1.25 })
    await Promise.resolve()
    expect(fail).toHaveBeenCalledOnce()
  })
})
describe('Device-only file binding', () => {
  it('accepts a user file handle, not a URL, directory, path, empty file or HTML', () => {
    expect(validRef('sc:123')).toBe(true)
    expect(validRef('')).toBe(false)
    for (const raw of [null, { handle: 'https://example.test/x.mp4' }, { handle: { kind: 'directory' } }, { path: '/test/clip' }])
      expect(readBinding(raw)).toBeNull()
    const handle = { kind: 'file', getFile: async () => ({}) }
    expect(readBinding({ handle, offset: 2.224 })).toEqual({ handle, offset: 2.2 })
    expect(videoFile({ size: 12, type: 'text/html', name: 'fake.mp4' } as File)).toBe(false)
    expect(videoFile({ size: 0, type: 'video/webm', name: 'x.webm' } as File)).toBe(false)
    expect(videoFile({ size: 42, type: 'video/webm', name: 'x.webm' } as File)).toBe(true)
    expect(clampOffset(Infinity)).toBe(0)
    expect(clampOffset(1e8)).toBe(600)
  })
})
