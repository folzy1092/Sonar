import { describe, expect, it } from 'vitest'
import { LOW_MIX_WORKLET } from './low-mix'

type Pair = [Float32Array, Float32Array]
type Processor = { process(inputs: Float32Array[][], outputs: Pair[]): boolean }
function render(rate: number, a: Pair, b: Pair, size = 128) {
  let make!: () => Processor
  new Function('AudioWorkletProcessor', 'registerProcessor', 'sampleRate', LOW_MIX_WORKLET)(
    class {}, (_name: string, C: new () => Processor) => { make = () => new C() }, rate)
  const p = make()
  const out: Pair = [new Float32Array(a[0].length), new Float32Array(a[0].length)]
  for (let i=0; i<out[0].length; i+=size) {
    const block = (x: Pair): Pair => [x[0].subarray(i,i+size), x[1].subarray(i,i+size)]
    p.process([block(a),block(b)], [block(out)])
  }
  return out
}
function tone(rate: number, hz: number, gain = 0.4, shift = 0) {
  return Float32Array.from({length:rate}, (_, i) => gain * Math.sin(Math.PI * 2 * hz * i / rate + shift))
}
function rms(a: Float32Array, start = a.length / 2) {
  let s = 0
  for (let i = start; i < a.length; ++i) s += a[i]*a[i]
  return Math.sqrt(s / (a.length-start))
}
describe.each([24000, 44100, 48000])('Проба низа на %i Гц', rate => {
  const a = tone(rate, 64)
  const silent = new Float32Array(rate)
  it('у совпавших басов снижает избыток, у взаимно гасящихся оставляет один, независимо в L и R', () => {
    const [l, r] = render(rate,[a,a],[a,tone(rate,64,-0.4)])
    expect(rms(l) / rms(a)).toBeLessThan(1.56)
    expect(rms(l) / rms(a)).toBeGreaterThan(1.35)
    expect(rms(r) / rms(a)).toBeGreaterThan(0.8)
    expect(rms(r) / rms(a)).toBeLessThan(1.01)
  })
  it('тихий второй вход не убирает низ первого и не переносит его в другой канал', () => {
    const [l,r] = render(rate,[a,silent],[silent,a])
    expect(l.every((x,i) => x===a[i])).toBe(true)
    expect(r.every((x,i) => x===a[i])).toBe(true)
  })
  it('после передачи и паузы сухой сигнал возвращается точно', () => {
    const b = tone(rate,64,-0.4)
    b.fill(0, rate/4)
    const [l,r] = render(rate,[a,silent],[b,silent])
    expect(l.slice(0.9*rate).every((x,i) => x===a[i+0.9*rate])).toBe(true)
    expect(r.some(x=>x!==0)).toBe(false)
  })
  it('не путает высокочастотное совпадение и независимый ритм с конфликтом баса', () => {
    const h = tone(rate, 3800)
    const [l,r] = render(rate,[h,a],[h,tone(rate, 64, 0.4, Math.PI / 2)])
    expect(rms(l)/rms(h)).toBeCloseTo(2, 3)
    expect(rms(r)/rms(a)).toBeCloseTo(Math.SQRT2, 2)
  })
  it('не зависит от разбиения на блоки и от порядка входов при разной громкости', () => {
    const b = tone(rate,64,-0.34)
    const [l] = render(rate,[a,a],[b,b])
    for (const size of [1, 31, 63, 65, 257, 1024, 4096]) {
      const [r] = render(rate,[b,b],[a,a],size)
      expect(l.every((x,i) => x===r[i])).toBe(true)
    }
    expect(rms(l)/rms(a)).toBeGreaterThan(0.8)
  })
})
