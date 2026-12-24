import { describe, expect, it } from 'vitest'
import { DEFAULT_SURFACE_OPACITY, surfaceMaterial, surfaceOpacity } from './player-material'

describe('scoped player material', () => {
  it('only glass opts into transparency; absent/unknown is matte', () => {
    for (const raw of [undefined, null, '', 'standard', 'matte', true, 'Glass']) expect(surfaceMaterial(raw)).toBe('matte')
    expect(surfaceMaterial('glass')).toBe('glass')
  })
  it('keeps bounded persisted glass opacity, defaults safely, and snaps to slider step', () => {
    expect(DEFAULT_SURFACE_OPACITY).toBe(35)
    for (const raw of [null, undefined, '5', NaN, Infinity, -Infinity]) expect(surfaceOpacity(raw)).toBe(35)
    expect(surfaceOpacity(-1)).toBe(5)
    expect(surfaceOpacity(5)).toBe(5)
    expect(surfaceOpacity(32)).toBe(30)
    expect(surfaceOpacity(33)).toBe(35)
    expect(surfaceOpacity(100)).toBe(100)
    expect(surfaceOpacity(300)).toBe(100)
  })
})
