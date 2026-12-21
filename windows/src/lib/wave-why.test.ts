import { describe, expect, it, vi } from 'vitest'

vi.mock('./settings.svelte', () => ({ settings: { get: () => 'ru' } }))

const { freshShort, waveWhyText } = await import('./wave-why')

describe('«Свежее» в Sonar Mix', () => {
  it('добор не из новинок — плашка; всё свежее или другой режим — нет', () => {
    const fresh = { why: { kind: 'fresh' as const } }
    const similar = { why: { kind: 'similar' as const } }
    expect(freshShort('fresh', [fresh, similar])).toBe(true)
    expect(freshShort('fresh', [fresh, fresh])).toBe(false)
    expect(freshShort('own', [similar])).toBe(false)
    expect(freshShort('fresh', [{}])).toBe(true)
  })
  it('каталожный добор новому слушателю не приписывает лайки или историю', () => {
    expect(waveWhyText({ kind: 'filter' })).toBe('Подходит под выбранный фильтр')
  })
  it('причина у свежего трека', () => {
    expect(waveWhyText({ kind: 'fresh' })).toBe('Свежий релиз: ты его ещё не слышал')
  })
})
