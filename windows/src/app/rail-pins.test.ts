import { describe, expect, it } from 'vitest'
import { addPin, cleanPins, fitPins, isPinned, movePin, PINS_MAX, pinKind, railPins, removePin, seedPins, togglePin, visiblePins, type PinItem } from './rail-pins'
import type { Playlist } from '../lib/api'

const ID = (n: number) => `pl_${String(n).padStart(26, '0')}`

const pl = (id: string, updated_at: number, hidden = false): Playlist => ({
  id,
  name: `name ${id}`,
  hidden,
  source_ref: null,
  created_at: 0,
  updated_at,
  track_count: 0,
  duration_ms: 0,
  covers: [`https://c/${id}.jpg`],
  tracks: null,
  owner: null,
  collaborators: [],
})

const pin = (ref: string): PinItem => ({ ref, title: ref, cover: null })

describe('плейлисты в панели Sonar', () => {
  it('свежие правки сверху, скрытых нет', () => {
    const got = railPins([pl('a', 1), pl('b', 3), pl('c', 2, true), pl('d', 2)])
    expect(got.map((p) => p.id)).toEqual(['b', 'd', 'a'])
  })

  it('не больше предела, исходный список не трогает', () => {
    const src = [pl('a', 1), pl('b', 2), pl('c', 3)]
    expect(railPins(src, 2).map((p) => p.id)).toEqual(['c', 'b'])
    expect(src.map((p) => p.id)).toEqual(['a', 'b', 'c'])
  })
})

describe('закрепы (PC_POLISH 2.2в)', () => {
  it('разбирает ссылки всех видов', () => {
    expect(pinKind('liked')).toBe('liked')
    expect(pinKind('downloads')).toBe('downloads')
    expect(pinKind('wave')).toBe('wave')
    expect(pinKind(ID(1))).toBe('own')
    expect(pinKind('scpl:123')).toBe('playlist')
    expect(pinKind('ympl:42:1001')).toBe('playlist')
    expect(pinKind('ytpl:PL123')).toBe('playlist')
    expect(pinKind('sppl:37i9')).toBe('playlist')
    expect(pinKind('ymalb:555')).toBe('album')
    expect(pinKind('sca:999')).toBe('artist')
    expect(pinKind('sc:123')).toBeNull()
    expect(pinKind('pl_0a1b2c3d4e5f6a7b')).toBe('own') // плейлист с iPhone (16 hex)
    expect(pinKind('pl_')).toBeNull()
    expect(pinKind('pl_a-b')).toBeNull()
    expect(pinKind('')).toBeNull()
  })

  it('первый запуск — Любимые и свежие свои, как было', () => {
    const got = seedPins([pl(ID(1), 1), pl(ID(2), 5), pl(ID(3), 3, true)])
    expect(got.map((p) => p.ref)).toEqual(['liked', ID(2), ID(1)])
    expect(got[1]).toEqual({ ref: ID(2), title: `name ${ID(2)}`, cover: `https://c/${ID(2)}.jpg` })
  })

  it('добавляет в конец, повтор обновляет на месте, предел держит', () => {
    let pins = addPin([pin('liked')], pin('ymalb:1'))
    expect(pins.map((p) => p.ref)).toEqual(['liked', 'ymalb:1'])
    pins = addPin(pins, { ref: 'liked', title: 'x', cover: 'c' })
    expect(pins).toHaveLength(2)
    expect(pins[0].cover).toBe('c')
    expect(addPin(pins, pin('sc:1'))).toHaveLength(2)
    const full = Array.from({ length: PINS_MAX }, (_, i) => pin(ID(i)))
    expect(addPin(full, pin('wave'))).toHaveLength(PINS_MAX)
  })

  it('открепить и переключить', () => {
    const pins = [pin('liked'), pin('wave')]
    expect(removePin(pins, 'liked').map((p) => p.ref)).toEqual(['wave'])
    expect(isPinned(togglePin(pins, pin('wave')), 'wave')).toBe(false)
    expect(isPinned(togglePin(pins, pin('downloads')), 'downloads')).toBe(true)
  })

  it('перетаскивание меняет порядок, за края не выходит', () => {
    const pins = ['a', 'b', 'c', 'd'].map((r) => pin(`ymalb:${r}`))
    expect(movePin(pins, 0, 2).map((p) => p.ref.slice(-1))).toEqual(['b', 'c', 'a', 'd'])
    expect(movePin(pins, 3, 0).map((p) => p.ref.slice(-1))).toEqual(['d', 'a', 'b', 'c'])
    expect(movePin(pins, 1, 99).map((p) => p.ref.slice(-1))).toEqual(['a', 'c', 'd', 'b'])
    expect(movePin(pins, 9, 0)).toEqual(pins)
  })

  it('чистит битую настройку', () => {
    expect(cleanPins(null)).toEqual([])
    expect(cleanPins([{ ref: 'liked' }, { ref: 'liked' }, { ref: 'sc:1' }, 5, { ref: 'scpl:1', title: 'T', cover: '' }])).toEqual([
      { ref: 'liked', title: '', cover: null },
      { ref: 'scpl:1', title: 'T', cover: null },
    ])
  })

  it('свои — со свежими данными, удалённых и скрытых не видно, «Скачанное» — когда что-то скачано', () => {
    const pins = [pin('liked'), pin(ID(1)), pin(ID(2)), pin(ID(3)), pin('downloads'), pin('scpl:7')]
    const playlists = [pl(ID(1), 1), pl(ID(2), 1, true)]
    const shown = visiblePins(pins, { playlists, hasDownloads: false })
    expect(shown.map((p) => p.ref)).toEqual(['liked', ID(1), 'scpl:7'])
    expect(shown[1].title).toBe(`name ${ID(1)}`)
    expect(visiblePins(pins, { playlists, hasDownloads: true }).map((p) => p.ref)).toContain('downloads')
  })

  it('в офлайне закрепы сервисов спрятаны, своё — на месте', () => {
    const pins = [pin('liked'), pin('wave'), pin(ID(1)), pin('scpl:7'), pin('ymalb:2'), pin('sca:3')]
    const shown = visiblePins(pins, { playlists: [pl(ID(1), 1)], hasDownloads: false, offline: true })
    expect(shown.map((p) => p.ref)).toEqual(['liked', 'wave', ID(1)])
  })

  it('не влезли — последнее место под «⋯»', () => {
    expect(fitPins(3, 200, 40, 8)).toEqual({ shown: 3, more: false })
    expect(fitPins(10, 200, 40, 8)).toEqual({ shown: 3, more: true })
    expect(fitPins(5, 0, 40, 8)).toEqual({ shown: 0, more: true })
  })
})
