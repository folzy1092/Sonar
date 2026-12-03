import { describe, expect, it } from 'vitest'

const { MOOD_KEYS, MOOD_MODES, isMoodKey, moodLabel, normalizeMoods, toggleMood } = await import('./track-moods')

describe('теги настроения на треке', () => {
  it('чужие ключи — мимо, порядок как в списке, без повторов', () => {
    expect(normalizeMoods(['party', 'gym', 'run', 'run'])).toEqual(['run', 'party'])
    expect(normalizeMoods([])).toEqual([])
  })

  it('клик ставит и снимает тег, не ломая порядок', () => {
    expect(toggleMood(['night'], 'run')).toEqual(['run', 'night'])
    expect(toggleMood(['run', 'night'], 'run')).toEqual(['night'])
    expect(toggleMood([], 'sleep')).toEqual(['sleep'])
  })

  it('у каждого тега есть подпись и настроение волны', () => {
    for (const k of MOOD_KEYS) {
      expect(moodLabel(k)).not.toContain('::')
      expect(MOOD_MODES[k].length).toBeGreaterThan(0)
    }
    expect(isMoodKey('work')).toBe(true)
    expect(isMoodKey('genre')).toBe(false)
  })
})
