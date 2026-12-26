import { describe, expect, it } from 'vitest'
import { duration, levels, paths, signal } from './transition-demo'

describe('Сравнение двух длин сведения на странице', () => {
  it('отличается ширина перехода, общий центр и сумма мощностей совпадают', () => {
    expect(levels(1,1)[1]).toBe(0)
    expect(levels(1,4)[1]).toBeGreaterThan(0)
    expect(paths(1)).not.toEqual(paths(4))
    for (const width of [1,4] as const) {
      expect(levels(2.5,width)[0]).toBeCloseTo(Math.SQRT1_2)
      for (let k=1;k<100;k++) {
        const [a,b] = levels(k/20,width)
        expect(a*a+b*b).toBeCloseTo(1,10)
      }
    }
  })
  it('в 44,1 и 48 кГц одинаковая длина, тихие края, пики с запасом, в центре оба сигнала', () => {
    for (const rate of [44100,48000]) for (const width of [1,4] as const) {
      const samples = new Float32Array(rate*duration)
      signal(samples, rate, width)
      expect(samples[0]).toBe(0)
      expect(Math.abs(samples.at(-1)!)).toBeLessThan(0.0001)
      expect(samples.every(v=>Number.isFinite(v) && Math.abs(v)<.114)).toBe(true)
      const amplitude = (start:number, frequency:number) => {
        let sum=0
        for (let i=Math.round(start*rate);i<Math.round((start+.2)*rate);i++) sum+=samples[i]*Math.sin(2*Math.PI*frequency*i/rate)
        return sum/(rate*.1)
      }
      expect(amplitude(.1,319)).toBeCloseTo(.08,2)
      expect(amplitude(4.6,637)).toBeCloseTo(.08,2)
      for (const hz of [319,637]) expect(amplitude(2.4,hz)).toBeCloseTo(.056,2)
    }
  })
})
