// Device-only, muted background. Positive offset skips an introduction in the video.
export const OFFSET_LIMIT = 600
export const clampOffset = (n: unknown) => typeof n === 'number' && Number.isFinite(n)
  ? Math.max(-OFFSET_LIMIT, Math.min(OFFSET_LIMIT, Math.round(n * 10) / 10)) : 0

export interface Frame {
  positionMs: number
  rate: number
  playing: boolean
  visible: boolean
  duration: number
  currentTime: number
  offset: number
}

export function videoFrame(f: Frame) {
  const at = f.positionMs / 1000 + clampOffset(f.offset)
  const show = f.visible && Number.isFinite(f.duration) && f.duration > 0 && Number.isFinite(at) && at >= 0 && at < f.duration
  const rate = Number.isFinite(f.rate) && f.rate > 0 ? Math.max(.0625, Math.min(16, f.rate)) : 1
  const seek = show && (!Number.isFinite(f.currentTime) || Math.abs(f.currentTime - at) > (f.playing ? .3 : .025))
  return { show, play: show && f.playing, seek, at, rate }
}

export function syncLocalVideo(video: HTMLVideoElement, frame: Frame, fail: () => void) {
  const out = videoFrame(frame)
  video.muted = true
  video.defaultMuted = true
  video.volume = 0
  if (!out.play && !video.paused) video.pause()
  if (out.show) {
    try {
      if (video.playbackRate !== out.rate) video.playbackRate = out.rate
      if (out.seek) video.currentTime = out.at
      if (out.play && video.paused) void video.play().catch(e => {
        if (e?.name !== 'AbortError') fail()
      })
    } catch { fail() }
  }
  return out.show
}
