import { it, expect } from 'vitest'
import { tonalWindows } from './local-key'
import { keyOfChroma } from './key'

// Распределения энергии, без мелодии и аудиозаписи.
it('устойчивый до мажор в основной части, ре мажор на выходе и неизвестное окончание', () => {
  const c = new Float32Array([5, 2, 3.5, 2, 4.5, 4, 2, 4.5, 2, 3.5, 1.5, 4])
  const d = c.map((_, i) => c[(i+10)%12])
  const all = [...Array(50).fill(c), ...Array(8).fill(d), ...Array(6).fill(new Float32Array(12))]
  const sums = Array.from(c, (_, i) => 50*c[i] + 8*d[i])
  expect(keyOfChroma(sums).key).toBe(0)
  const { localKey, localKeyConf } = tonalWindows(all)
  expect(localKey).toHaveLength(all.length)
  expect(localKey[15]).toBe(0)
  expect(localKey[54]).toBe(2)
  expect(localKeyConf[54]).toBeGreaterThanOrEqual(15)
  expect(localKey.at(-1)).toBe(-1)
  expect(localKeyConf.at(-1)).toBe(0)
})
