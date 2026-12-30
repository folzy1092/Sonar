import { describe, expect, it } from 'vitest'
import { awaitLevelerConvergence, LEVELER_EXPECTED_RATIO as expected } from './leveler-fixture'

function clock(speed: number, gainAt: (audio: number) => number, state = 'running', waitOverride?: number) {
  let wall = 0, audio = 0
  const fixture = {
    wallNow: () => wall, audioNow: () => audio, state: () => state,
    ratio: () => gainAt(audio), gain: () => gainAt(audio),
    wait: async (ms: number) => { wall += waitOverride ?? ms; audio = wall * speed / 1000 },
  }
  return fixture
}

describe('real WebKit leveler fixture convergence', () => {
  it('passes a fast leveler only after two distinct audio samples', async () => {
    const c = clock(1, () => expected)
    expect(await awaitLevelerConvergence(c)).toContain('consecutive 2')
    expect(c.audioNow()).toBeCloseTo(.2)
  })

  it('reproduces the old 1.5 s wall-clock false negative under a slow audio clock', async () => {
    // Slow mode is the intentional in-track gain time constant (1.2 s). The prior
    // check observed 0.723 at 1.5 wall seconds on a hosted macOS runner. Model a
    // first interval target scheduled after 0.1 audio seconds, with a slow clock.
    const gainAt = (audio: number) => expected + (1 - expected) * Math.exp(-Math.max(0, audio - .1) / 1.2)
    const c = clock(.52, gainAt)
    expect(gainAt(1.5 * .52)).toBeGreaterThan(.7)
    const result = await awaitLevelerConvergence(c)
    expect(result).toContain('consecutive 2')
    expect(c.audioNow()).toBeGreaterThan(3)
    expect(c.wallNow()).toBeLessThan(8000)
    expect(c.ratio()).toBeCloseTo(expected, 1)
  })

  it.each([0, .1, .75, 1])('rejects silence or a wrong stable gain (%s)', async (ratio) => {
    const c = clock(1, () => ratio)
    await expect(awaitLevelerConvergence(c)).rejects.toThrow('convergence timeout')
    expect(c.audioNow()).toBeGreaterThan(5)
  })

  it('does not count the same analyser snapshot with a stalled audio clock', async () => {
    const c = clock(0, () => expected)
    await expect(awaitLevelerConvergence(c)).rejects.toThrow('wall 8000.0ms')
  })

  it('fails a stalled/invalid context or nonfinite meter, even if a later sample might pass', async () => {
    await expect(awaitLevelerConvergence(clock(1, () => expected, 'suspended'))).rejects.toThrow('invalid initial state')
    await expect(awaitLevelerConvergence(clock(1, () => NaN))).rejects.toThrow('invalid state')
  })

  it('requires consecutive in-band snapshots instead of counting intermittent matches', async () => {
    const c = clock(1, audio => Math.round(audio * 10) % 2 ? expected : .8)
    await expect(awaitLevelerConvergence(c)).rejects.toThrow('convergence timeout')
  })

  it('rejects a sample returned after the wall deadline instead of accepting it', async () => {
    const c = clock(.4, () => expected, 'running', 8100)
    await expect(awaitLevelerConvergence(c)).rejects.toThrow('wall 8100.0ms')
  })
})
