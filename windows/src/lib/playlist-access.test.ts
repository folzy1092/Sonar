import { readFileSync } from 'node:fs'
import { describe, it, expect } from 'vitest'
import type { Playlist } from './api'
import { makeOrder, nextPos } from '../player/queue'
import { additionRoom, PlaylistAccess, playableEntries } from './playlist-access'

const cases = readFileSync('../docs/fixtures/playlist-access.tsv', 'utf8').trim().split(/\r?\n/).filter(line => !line.startsWith('#'))
const ids = (text: string) => text === '-' ? [] : text.split(',').map(x => 'row-' + x)

const exportDir = process.env.SONAR_Q18_DIR
it.runIf(exportDir)('SVC-02, T18. Сохранённый порядок ПК после синхронизации и удаления с iPhone', () => {
  const read = (name: string): string[] => JSON.parse(readFileSync(`${exportDir}/${name}.json`, 'utf8'))
  for (const phase of ['before', 'after']) {
    const actual = read(phase + '-pc')
    const expected = read(phase + '-ids')
    const access = new PlaylistAccess(actual, 500)
    expect(actual).toEqual(expected)
    const visible = actual.map(item_id => ({ item_id })).reverse()
    expect(access.queue(visible).map(row => row.item_id)).toEqual(expected.slice(0, 500).reverse())
    expect(access.allows(read('before-ids')[500])).toEqual(phase === 'after')
  }
})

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


const rows = Array.from({ length: 2000 }, (_, index) => ({
  item_id: 'k' + (index + 1), ref: index === 500 ? 'sc:50' : 'sc:' + (index + 1),
}))
const ordinary = { tracks: rows, track_count: rows.length, owner: null, collaborators: [] } as unknown as Playlist

it('T05–06. Одинаковый ref внутри границы, за ней и в другом списке', () => {
  const first = playableEntries(ordinary, true)
  const other = { ...ordinary, tracks: [...first.slice(0, 6), { ...first[49], item_id: 'other' }] }
  expect(first.filter(row => row.ref === 'sc:50').map(row => row.item_id)).toEqual(['k50'])
  expect(playableEntries(other, true)[6]).toMatchObject({ ref: 'sc:50', item_id: 'other' })
})

it.each([[1], [500], [501], [15, 499, 780]].map(batch => ({ batch })))('T07. Удаление $batch и возврат тех же строк', ({ batch }) => {
  const remaining = rows.filter((_, index) => !batch.includes(index + 1))
  const access = new PlaylistAccess(remaining.map(x => x.item_id), 500)
  expect(access.queue(remaining)).toEqual(remaining.slice(0, 500))
  expect(access.remaining).toBe(0)
  expect(new PlaylistAccess(['k1'], 500).allows('gone')).toBe(false)
  expect(playableEntries(ordinary, true)).toEqual(rows.slice(0, 500))
})

it.each([3, 89, 1092])('T08–09. Обратный порядок, фильтр, перемешивание и повтор, seed %d', seed => {
  const access = new PlaylistAccess(rows.map(x => x.item_id), 500)
  expect(access.queue([rows[500], rows[899]])).toEqual([])
  const sorted = access.queue([...rows].reverse())
  const order = makeOrder(sorted.length, 0, true, () => ((seed = seed * 16807 % 2147483647) / 2147483647))
  const played = []
  let pos: number | null = 0
  while (pos !== null) {
    played.push(sorted[order[pos]].item_id)
    expect(nextPos(pos, order.length, 'one', false)).toBe(pos)
    pos = nextPos(pos, order.length, 'off', false)
  }
  expect(played[0]).toBe('k500')
  expect(new Set(played)).toEqual(new Set(rows.slice(0, 500).map(x => x.item_id)))
})

it('Вместимость не относится к совместным и выключена без действующего ограничения', () => {
  expect(additionRoom({ ...ordinary, tracks: null, track_count: 499 }, true)).toBe(1)
  expect(additionRoom({ ...ordinary, tracks: null, track_count: 500 }, true)).toBe(0)
  expect(additionRoom({ ...ordinary, track_count: 499 }, true)).toBe(0)
  expect(additionRoom(ordinary, false)).toBeNull()
  expect(additionRoom({ ...ordinary, collaborators: [{} as Playlist['collaborators'][number]] }, true)).toBeNull()
})
