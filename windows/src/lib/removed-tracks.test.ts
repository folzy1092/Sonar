import { expect, it } from 'vitest'
import { isRemovedError } from './removed-tracks.svelte'

it('N08 · только подтверждённый 404 потока SoundCloud, без отметок на ошибки сети и ограничения запросов',()=>{
  const missing='SoundCloud: track unavailable (HTTP 404)'
  expect(isRemovedError('sc:1',missing)).toBe(true)
  expect(isRemovedError('ym:1',missing)).toBe(false)
  for (const error of ['offline','timeout','SoundCloud: offline','SoundCloud: limit (HTTP 429)',
    'SoundCloud: timeout (HTTP 504)','SoundCloud: private (HTTP 403)','HTTP 404','Yandex: missing (HTTP 404)'])
    expect(isRemovedError('sc:1',error)).toBe(false)
})
