import { expect, it } from 'vitest'
import { waveChoiceKey, waveChoices } from './wave-controls'

it('normalizes unknown defaults and keeps novelty, genre and language independent', () => {
  const ordinary = waveChoices(null, undefined, 'x')
  expect(ordinary).toEqual({ discovery: 'medium', track_language: 'any', genre: 'any' })
  const chosen = waveChoices('high', 'en', 'rap')
  expect(chosen).toEqual({ discovery: 'high', track_language: 'en', genre: 'rap' })
  expect(waveChoiceKey('sad', chosen)).not.toBe(waveChoiceKey('sad', waveChoices('high', 'ru', 'rap')))
  expect(waveChoices(chosen.discovery, 'any', 'any')).toEqual({ discovery: 'high', track_language: 'any', genre: 'any' })
})
