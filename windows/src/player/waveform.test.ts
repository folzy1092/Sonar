import { expect, it, vi } from 'vitest'
import { audioPeaks, foldPeaks, WaveformCache } from './waveform'

it('берёт максимум двух каналов и последнего блока на всех масштабах', async () => {
  const l = new Float32Array(44101), r = new Float32Array(44101)
  l[3] = .75
  r[3] = -.75
  l[99] = NaN
  r[44100] = -.5
  const pcm = { length: l.length, numberOfChannels: 2, getChannelData: (i:number) => i ? r : l } as AudioBuffer
  const peaks = await audioPeaks(pcm, new AbortController().signal)
  for (const width of [2, 37, 90, 192, 320, 4096, 6000]) {
    const bars = foldPeaks(peaks, width)
    expect(bars[0]).toEqual(.75)
    expect(bars.at(-1)).toEqual(.5)
    expect(bars.every(Number.isFinite)).toBe(true)
    expect(bars.slice(1,-1).every(x=>x === 0)).toBe(true)
  }
})

it('два ползунка делят декодер, снятый слушатель не принимает результат', async () => {
  const load = vi.fn(async () => Float32Array.of(1))
  const cache = new WaveformCache(load)
  const a = vi.fn(), b = vi.fn()
  const stop = cache.watch('one', a)
  cache.watch('one', b)
  stop()
  await vi.waitFor(() => expect(b).toHaveBeenCalledOnce())
  expect(a).not.toHaveBeenCalled()
  cache.watch('one', a)
  expect(a).toHaveBeenCalledOnce()
  expect(load).toHaveBeenCalledOnce()
})

it('не сохраняет ответ прошлого владельца, освобождает старые карты и повторяет ошибку при новом запросе', async () => {
  let resume!: () => void
  const waiting = new Promise<void>(resolve => { resume = resolve })
  const load = vi.fn(async (ref:string) => {
    if (ref === 'old') await waiting
    if (ref === 'bad') throw new Error('decode')
    return Float32Array.of(1)
  })
  const cache = new WaveformCache(load, 1)
  const old = vi.fn(), current = vi.fn()
  cache.watch('old', old)
  await Promise.resolve()
  cache.clear()
  cache.watch('bad', current)
  cache.watch('new', current)
  resume()
  await vi.waitFor(() => expect(current).toHaveBeenCalledOnce())
  expect(old).not.toHaveBeenCalled()
  cache.watch('bad', current)
  cache.watch('another', current)
  await vi.waitFor(() => expect(current).toHaveBeenCalledTimes(2))
  cache.watch('new', current)
  await vi.waitFor(() => expect(current).toHaveBeenCalledTimes(3))
  expect(load.mock.calls.map(args=>args[0])).toEqual(['old','bad','new','bad','another','new'])
})
