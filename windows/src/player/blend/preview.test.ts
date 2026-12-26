import { describe, expect, it, vi } from 'vitest'
import { PreviewOutput, matchLevels } from './preview'

function buffer(sample: number) {
  return { numberOfChannels: 2, duration: 30, length: 4,
    getChannelData: () => Float32Array.of(sample, -sample, 0, sample) } as unknown as AudioBuffer
}

describe('Локальное сравнение', () => {
  it('выравнивает средний уровень, оставляет запас до пика, не усиливает тихую версию', () => {
    const [a, b] = matchLevels([buffer(0.4), buffer(1.2)])
    expect(a).toBe(1)
    expect(0.4 * a).toBeCloseTo(1.2 * b)
    expect(matchLevels([buffer(1.8)])[0]).toBeCloseTo(0.5)
    expect(() => matchLevels([buffer(0)])).toThrow()
    expect(() => matchLevels([buffer(NaN)])).toThrow()
  })

  it('быстрая смена версии сохраняет время. Запоздалый конец предыдущей не глушит следующую', () => {
    const starts: number[] = [], callbacks: (() => void)[] = []
    let active = 0
    const ctx = {
      currentTime: 6,
      createGain: () => ({ gain: { cancelScheduledValues() {}, setValueAtTime() {}, linearRampToValueAtTime() {} }, disconnect() {}, connect() {} }),
      createBufferSource: () => ({
        onended: () => {}, connect: (node: AudioNode) => node, disconnect() {},
        start(_: number, offset: number) {
          callbacks.push(this.onended)
          starts.push(offset)
          expect(++active).toBe(1)
        },
        stop() { active-- },
      }),
    }
    const ended = vi.fn()
    const output = new PreviewOutput({ context: ctx } as unknown as AudioNode, [buffer(0.1), buffer(0.2)], ended)
    for (let i = 0; i < 40; i++) {
      ctx.currentTime = 6 + i / 4
      output.switchTo(i % 2, 0.5)
      if (i) callbacks[i - 1]()
      expect(starts.at(-1)).toBeCloseTo(i / 4 + (i ? 0.008 : 0), 6)
      expect(ended).not.toHaveBeenCalled()
    }
    output.stop()
    callbacks[39]()
    expect(active).toBe(0)
    expect(ended).not.toHaveBeenCalled()
    output.switchTo(0, 0.5)
    expect(starts.at(-1)).toBe(0)
    callbacks[40]()
    expect(ended).toHaveBeenCalledOnce()
  })
})
