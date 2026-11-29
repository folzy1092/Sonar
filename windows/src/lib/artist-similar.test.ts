import { describe, expect, it } from 'vitest'
import { mergeSimilar, neighborArtists } from './artist-similar'
import type { Neighbor } from './artist-map/api'

const nb = (key: string, refs: string[], weight: number): Neighbor => ({ key, name: key.toUpperCase(), refs, avatar_url: null, weight, discovered: true })

describe('«Похожие» у исполнителя', () => {
  // как отдаёт artist_neighbors: сильные первыми
  const list = [nb('x', [], 9), nb('lena', ['yma:5', 'sca:2'], 3), nb('mo', ['sca:3'], 1)]

  it('общие треки — сильные первыми, ссылка того же сервиса, без узлов без ссылок', () => {
    const got = neighborArtists(list, 'sca:1')
    expect(got.map((a) => a.ref)).toEqual(['sca:2', 'sca:3'])
  })

  it('свои связи, потом сервис; без повторов и самого исполнителя', () => {
    const own = neighborArtists(list, 'sca:1')
    const service = [
      { ref: 'sca:3', name: 'MO', avatar_url: null, followers: 10, url: null },
      { ref: 'sca:9', name: 'New', avatar_url: null, followers: 5, url: null },
      { ref: 'sca:1', name: 'KAI', avatar_url: null, followers: 1, url: null },
    ]
    expect(mergeSimilar(own, service, 'sca:1').map((a) => a.ref)).toEqual(['sca:2', 'sca:3', 'sca:9'])
  })
})
