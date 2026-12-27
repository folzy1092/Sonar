import { readFileSync } from 'node:fs'
import { describe, it, expect } from 'vitest'
import type { Playlist } from './api'
import { PlaylistAccess, playableEntries } from './playlist-access'

const cases = readFileSync('../docs/fixtures/playlist-access.tsv', 'utf8').trim().split(/\r?\n/).filter(line => !line.startsWith('#'))
const ids = (text: string) => text === '-' ? [] : text.split(',').map(x => 'row-' + x)

describe('Ранг сохранённого вхождения', () => {
  it.each(cases)('%s', line => {
    const [mode, count, deleted, shown, result, active, space] = line.split('\t')
    const limit = mode === 'free' ? 500 : mode === 'deep' ? 2000 : null
    const gone = new Set(ids(deleted))
    const original = Array.from({length: Number(count)}, (_, i) => 'row-' + (i + 1)).filter(id => !gone.has(id))
    const access = new PlaylistAccess(original, limit)
    const visible = ids(shown).map(item_id => ({ item_id, ref: 'sc:1' }))
    expect(access.queue(visible).map(x => x.item_id)).toEqual(ids(result))
    expect(original.filter(id => access.allows(id))).toHaveLength(Number(active))
    expect(access.remaining).toBe(space === '-' ? null : Number(space))
  })
})

it('Контекст быстрого запуска учитывает только свой обычный список и актуальный режим', () => {
  const tracks = Array.from({ length: 501 }, (_, index) => ({ item_id: String(index), ref: 'sc:8' }))
  const pl = { tracks, owner: null, collaborators: [] } as unknown as Playlist
  const member = { username: 'viewer' } as NonNullable<Playlist['owner']>
  expect(playableEntries(pl, true)).toEqual(tracks.slice(0, 500))
  expect(playableEntries(pl, false)).toBe(tracks)
  expect(playableEntries({ ...pl, owner: member }, true)).toBe(tracks)
  expect(playableEntries({ ...pl, collaborators: [member] }, true)).toBe(tracks)
  expect(playableEntries({ ...pl, tracks: null }, true)).toEqual([])
})
