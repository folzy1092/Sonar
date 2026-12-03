import { describe, expect, it } from 'vitest'
import type { Track } from '../api'
import type { MapEdge, MapGraph, MapNode } from './api'
import { nextStop, pickStopTracks, walkable } from './walk'

const reasons = { feats: 0, prods: 0, follow: null, common: [], common_count: 0, similar: 1 }

function node(key: string, extra: Partial<MapNode> = {}): MapNode {
  return { key, name: key.toUpperCase(), refs: [], avatar_url: null, tracks: 1, plays: 0, weight: 1, discovered: true, ...extra }
}
const edge = (a: string, b: string, weight: number): MapEdge => ({ a, b, weight, reasons })
const track = (ref: string) => ({ ref, title: ref, artist: 'x', duration_ms: 1000 }) as Track

// a — b (5), a — c (3), b — d (4), c — e (2); f снаружи медиатеки без ссылки, g — со ссылкой
const graph: MapGraph = {
  nodes: [
    node('a'), node('b'), node('c'), node('d'), node('e'),
    node('f', { discovered: false }),
    node('g', { discovered: false, refs: ['sca:42'] }),
  ],
  edges: [edge('a', 'b', 5), edge('a', 'c', 3), edge('b', 'd', 4), edge('c', 'e', 2), edge('a', 'f', 9), edge('d', 'g', 1)],
}

describe('прогулка по карте', () => {
  it('идёт к самому сильному соседу, которого можно сыграть', () => {
    expect(nextStop(graph, ['a'], new Set(['a']))).toBe('b')
  })

  it('сосед без медиатеки и без страницы в сервисе пропускается', () => {
    expect(walkable(graph.nodes[5])).toBe(false)
    expect(walkable(graph.nodes[6])).toBe(true)
  })

  it('у остановки все соседи пройдены — шаг назад по маршруту', () => {
    const visited = new Set(['a', 'b', 'd', 'g'])
    expect(nextStop(graph, ['a', 'b', 'd', 'g'], visited)).toBe('c')
  })

  it('исполнитель снаружи медиатеки со ссылкой — тоже остановка', () => {
    expect(nextStop(graph, ['a', 'b', 'd'], new Set(['a', 'b', 'd']))).toBe('g')
  })

  it('идти некуда — конец', () => {
    const all = new Set(graph.nodes.map((n) => n.key))
    expect(nextStop(graph, ['a', 'c', 'e'], all)).toBeNull()
    expect(nextStop(graph, [], new Set())).toBeNull()
  })

  it('треки остановки — без сыгранных и повторов, не больше лимита', () => {
    const list = ['1', '2', '2', '3', '4', '5', '6'].map(track)
    expect(pickStopTracks(list, new Set(['1'])).map((t) => t.ref)).toEqual(['2', '3', '4', '5'])
    expect(pickStopTracks(list, new Set(), () => false, 2).map((t) => t.ref)).toEqual(['1', '2'])
    expect(pickStopTracks([], new Set())).toEqual([])
  })

  it('треки остановки — без недоступных и отсеянных (👎, «Никогда»)', () => {
    const list = ['1', '2', '3', '4'].map(track)
    const gone = { ...list[1], available: false }
    const picked = pickStopTracks([list[0], gone, list[2], list[3]], new Set(), (t) => t.ref === '3')
    expect(picked.map((t) => t.ref)).toEqual(['1', '4'])
  })
})
