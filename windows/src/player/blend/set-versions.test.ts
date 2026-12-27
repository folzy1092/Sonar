import { describe, expect, it } from 'vitest'
import type { ListTrack } from '../../lib/api'
import { checkedVersion, sameSource, setSource, versionKey, versionPoints, type SetVersion } from './set-versions'

const tracks = ['a','b'].map(item_id => ({
  item_id, ref: 'sc:7', title: 'Север', artist: 'Студия', available: true, duration_ms: 120000,
  url: 'https://example.invalid', cover_url: 'file:///private',
} as ListTrack))
const v: SetVersion = {
  v: 1, id: '1', createdMs: 1, undo: false, source: setSource(tracks), order: [1,0], pins: [1],
  basePins: [], curve: 'wave', minutes: 0, energy: [5,70,50], transitions: versionPoints([1,0], null),
}

describe('G07 · история сета', () => {
  it('различает вхождения одного ref, не хранит адреса и не создаёт фиктивную точку', () => {
    expect(checkedVersion(v).transitions).toEqual([{ from: 1, to: 0, kind: 'unknown' }])
    expect(sameSource(v, tracks)).toBe(true)
    expect(sameSource(v, [...tracks].reverse())).toBe(false)
    expect(sameSource(v, [{ ...tracks[0], available: false }, tracks[1]])).toBe(false)
    expect(JSON.stringify(v)).not.toMatch(/file:|https:/)
  })
  it('разделяет сервер, владельца и источник, без владельца не читает', () => {
    const key = versionKey('s','u','list')
    expect(versionKey('s',null,'list')).toBeNull()
    expect([versionKey('s2','u','list'), versionKey('s','u2','list'), versionKey('s','u','list2')]).not.toContain(key)
  })
  it('не восстанавливает повреждённое состояние', () => {
    for (const bad of [{ pins: [5] }, { order:[1,1] }, { order: [0,1] }, { transitions: [] }, { energy:[-1,5,0] },
      { transitions: [{kind:'echo', from:1,to:0,inMs:-1,outMs:0,overlapMs:3}] }]) {
      expect(() => checkedVersion({ ...v, ...bad } as SetVersion)).toThrow()
    }
  })
})
