import { describe, expect, it } from 'vitest'
import type { ListTrack } from './api'
import { compareLists, sameComparison, type Comparison } from './playlist-compare'

function list(id: string, ...refs: string[]) {
  return { id, name: id, tracks: refs.map((ref, i) =>
    ({ ref, title: 'Одна песня', artist: 'Один артист', item_id: id + i, available: true }) as ListTrack) }
}
const pair: Comparison = [
  list('pl_a', 'sc:1', 'sc:2', 'sc:1', 'sc:3', 'sc:3'),
  list('pl_b', 'sc:2', 'sp:1', 'sc:1', 'sp:1', 'sc:1'),
]
const refs = (tracks: ListTrack[]) => tracks.map(track => track.ref)

describe('Сравнение двух плейлистов', () => {
  it('различает версии и сервисы с одинаковой подписью, сохраняет первый порядок и исходники', () => {
    const before = structuredClone(pair)
    const { rows } = compareLists(pair, false, false)
    expect(refs(rows.common)).toEqual(['sc:1', 'sc:2'])
    expect(refs(rows.first)).toEqual(['sc:3'])
    expect(refs(rows.second)).toEqual(['sp:1'])
    expect(refs(rows.both)).toEqual(['sc:1', 'sc:2', 'sc:3', 'sp:1'])
    expect(pair).toEqual(before)
  })

  it('с повторами берёт общие строки из первого, а в объединении сохраняет и второй целиком', () => {
    const { rows } = compareLists(pair, true, false)
    expect(rows.common.map(t => t.item_id)).toEqual(['pl_a0', 'pl_a1', 'pl_a2'])
    expect(refs(rows.first)).toEqual(['sc:3', 'sc:3'])
    expect(refs(rows.second)).toEqual(['sp:1', 'sp:1'])
    expect(rows.both).toEqual([...pair[0].tracks, ...pair[1].tracks])
  })

  it('не теряет недоступные треки и обрабатывает пустые списки', () => {
    const input = list('pl_a', 'sc:1')
    input.tracks[0].available = false
    const { rows } = compareLists([input, list('favorites')], false, false)
    expect(rows.first).toEqual(input.tracks)
    expect(rows.second).toEqual([])
    expect(rows.common).toEqual([])
    expect(compareLists([list('pl_a'), list('pl_b')], true, false).rows.both).toEqual([])
  })

  it('учитывает ранг до удаления повторов. Другая запись за пределом в первом доступна во втором', () => {
    const first = list('pl_a', ...Array(500).fill('sc:1'), 'sp:2')
    const second = list('pl_b', 'sp:2')
    const { rows, excluded } = compareLists([first, second], false, true)
    expect(excluded).toBe(1)
    expect(rows.common).toEqual([])
    expect(rows.second).toEqual(second.tracks)
    expect(refs(compareLists([first, second], false, false).rows.common)).toEqual(['sp:2'])
  })

  it('не обрезает длинный список без лимитов', () => {
    const a = list('pl_a', ...Array.from({length: 10_000}, (_, i) => 'sc:' + i))
    expect(compareLists([a, a], false, false).rows.common).toHaveLength(10_000)
    expect(compareLists([a, a], true, false).rows.both).toHaveLength(20_000)
  })

  it('требует повторной проверки состава, имени и порядка, включая перестановку одинаковых треков', () => {
    expect(sameComparison(pair, structuredClone(pair))).toBe(true)
    const changed = list('pl_a', ...refs([...pair[0].tracks]))
    changed.tracks.reverse()
    expect(sameComparison(pair, [changed, pair[1]])).toBe(false)
    const reordered = [...pair[0].tracks]
    ;[reordered[0], reordered[2]] = [reordered[2], reordered[0]]
    expect(sameComparison(pair, [{ ...pair[0], tracks: reordered }, pair[1]])).toBe(false)
    expect(sameComparison(pair, [pair[0], { ...pair[1], name: 'Новое' }])).toBe(false)
    expect(sameComparison(pair, [pair[0], list('pl_b')])).toBe(false)
  })
})
