import { describe, expect, it } from 'vitest'
import { graphNeighbors, mergeSimilar } from './artist-similar'
import type { MapGraph } from './artist-map/api'

const node = (key: string, refs: string[]) => ({ key, name: key.toUpperCase(), refs, avatar_url: null, tracks: 1, plays: 0, weight: 1, discovered: true })
const edge = (a: string, b: string, weight: number) => ({ a, b, weight, reasons: {} as never })

describe('«Похожие» у исполнителя', () => {
  const graph = { nodes: [node('kai', ['sca:1']), node('lena', ['yma:5', 'sca:2']), node('mo', ['sca:3']), node('x', [])], edges: [edge('kai', 'mo', 1), edge('kai', 'lena', 3), edge('kai', 'x', 9), edge('lena', 'mo', 2)] } as unknown as MapGraph

  it('общие треки — сильные первыми, ссылка того же сервиса, без узлов без ссылок', () => {
    const got = graphNeighbors(graph, 'Kai', 'sca:1')
    expect(got.map((a) => a.ref)).toEqual(['sca:2', 'sca:3'])
  })

  it('свои связи, потом сервис; без повторов и самого исполнителя', () => {
    const own = graphNeighbors(graph, 'Kai', 'sca:1')
    const service = [
      { ref: 'sca:3', name: 'MO', avatar_url: null, followers: 10, url: null },
      { ref: 'sca:9', name: 'New', avatar_url: null, followers: 5, url: null },
      { ref: 'sca:1', name: 'KAI', avatar_url: null, followers: 1, url: null },
    ]
    expect(mergeSimilar(own, service, 'sca:1').map((a) => a.ref)).toEqual(['sca:2', 'sca:3', 'sca:9'])
  })
})
