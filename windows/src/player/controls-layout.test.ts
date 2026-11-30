import { describe, expect, it } from 'vitest'
import { screenGroup, trackGroup, transport } from './controls-layout'

// Тот же порядок проверяет iPhone: ios/SonarTests/PlayerControlsLayoutTests.swift
describe('кнопки полноэкранного плеера', () => {
  it('порядок совпадает с iPhone', () => {
    expect(transport).toEqual(['repeat', 'previous', 'play', 'next', 'shuffle'])
    expect(trackGroup).toEqual(['like', 'add', 'download'])
    expect(screenGroup).toEqual(['lyrics', 'sound'])
  })

  it('у каждой кнопки одно место, Т — в правой группе', () => {
    const all = [...transport, ...trackGroup, ...screenGroup]
    expect(new Set(all).size).toBe(all.length)
    expect(screenGroup[0]).toBe('lyrics')
    expect(trackGroup).not.toContain('lyrics')
  })
})
