import { describe, expect, test } from 'vitest'
import { offlineListCounts } from './offline-list-counts'

const count = (rows: readonly string[]) => rows.filter((s) => s === 'available').length
describe('offline Library counts', () => {
  test('one broken smart list cannot hide a valid playlist', async () => {
    expect(await offlineListCounts([
      ['working', async () => ({ tracks: ['available', 'missing', 'available'] })],
      ['broken', async () => { throw Error('unreadable') }],
    ], count)).toEqual({ working: 2 })
  })
  test('empty rows and a synchronous error do not mask other results', async () => {
    expect(await offlineListCounts([
      ['failed', () => { throw Error('unreadable') }], ['empty', async () => ({})],
      ['other', async () => ({ tracks: ['missing'] })],
    ], count)).toEqual({ empty: 0, other: 0 })
  })
})
