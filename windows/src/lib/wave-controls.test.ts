import { expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { WavePickRevision, waveChoiceKey, waveChoices } from './wave-controls'

it('normalizes unknown defaults and keeps novelty, genre and language independent', () => {
  const ordinary = waveChoices(null, undefined, 'x')
  expect(ordinary).toEqual({ discovery: 'medium', track_language: 'any', genre: 'any' })
  const chosen = waveChoices('high', 'en', 'rap')
  expect(chosen).toEqual({ discovery: 'high', track_language: 'en', genre: 'rap' })
  expect(waveChoiceKey('sad', chosen)).not.toBe(waveChoiceKey('sad', waveChoices('high', 'ru', 'rap')))
  expect(waveChoices(chosen.discovery, 'any', 'any')).toEqual({ discovery: 'high', track_language: 'any', genre: 'any' })
})

it('discards the oldest result on A → B → A, but not repeated identical readings', () => {
  const cases = readFileSync(new URL('../../../docs/fixtures/wave-options-revision.tsv', import.meta.url), 'utf8')
  // Git can check out TSV as CRLF on Windows. The terminator is not part of the observed choice.
  for (const separator of ['\n', '\r\n']) {
    const portable = cases.replace(/\r?\n/g, separator)
    for (const row of portable.split(/\r?\n/).filter(line => line && !line.startsWith('#'))) {
      const [from, to, expected, ...keys] = row.trim().split(/\s+/)
      const revision = new WavePickRevision()
      const stamps = keys.map(key => revision.observe(key))
      expect(stamps[Number(from)] === stamps[Number(to)], row).toBe(expected === 'true')
    }
  }
})
