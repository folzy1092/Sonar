/** Native WebKit fixture only: the production leveler is not changed. The full-scale sine
 *  hits the -9 dB attenuation floor, so expected RMS/baseline is 10^(-9/20). */
export const LEVELER_EXPECTED_RATIO = 10 ** (-9 / 20)
const TOLERANCE = 0.05
const AUDIO_LIMIT_SEC = 5
const WALL_LIMIT_MS = 8_000
const SAMPLE_MS = 100
// At 44.1 kHz this exceeds the 2048-frame analyser window. Never count the same
// audio snapshot twice merely because wall-clock timers ran twice.
const MIN_SAMPLE_AUDIO_SEC = 0.05

interface FixtureClock {
  wallNow: () => number
  audioNow: () => number
  state: () => string
  ratio: () => number
  gain: () => number
  wait: (ms: number) => Promise<void>
}

export async function awaitLevelerConvergence(clock: FixtureClock): Promise<string> {
  const wallStart = clock.wallNow(), audioStart = clock.audioNow()
  let previousAudio = audioStart, previousWall = wallStart, sampleAudio = audioStart, consecutive = 0
  let ratio = NaN
  const detail = () => `normalized ${ratio}, expected ${LEVELER_EXPECTED_RATIO}, gain ${clock.gain()}, ` +
    `audio ${(clock.audioNow() - audioStart).toFixed(3)}s, wall ${(clock.wallNow() - wallStart).toFixed(1)}ms, ` +
    `state ${clock.state()}, consecutive ${consecutive}`
  if (clock.state() !== 'running' || !Number.isFinite(audioStart) || !Number.isFinite(wallStart)) {
    throw Error('leveler invalid initial state: ' + detail())
  }
  while (true) {
    await clock.wait(SAMPLE_MS)
    const audio = clock.audioNow(), wall = clock.wallNow()
    ratio = clock.ratio()
    if (clock.state() !== 'running' || !Number.isFinite(audio) || !Number.isFinite(wall) ||
        !Number.isFinite(ratio) || ratio < 0 || audio < previousAudio || wall < previousWall) {
      throw Error('leveler invalid state: ' + detail())
    }
    if (audio - audioStart > AUDIO_LIMIT_SEC || wall - wallStart >= WALL_LIMIT_MS) {
      throw Error('leveler convergence timeout: ' + detail())
    }
    previousAudio = audio
    previousWall = wall
    if (audio - sampleAudio < MIN_SAMPLE_AUDIO_SEC) continue
    sampleAudio = audio
    if (ratio > 0 && Math.abs(ratio - LEVELER_EXPECTED_RATIO) <= TOLERANCE) {
      if (++consecutive >= 2) return detail()
    } else consecutive = 0
  }
}
