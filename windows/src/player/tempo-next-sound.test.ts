import { beforeEach, describe, expect, it, vi } from 'vitest'

// «Звук следующего трека» (баг владельца 2026-12-12): у A свой звук, B без своего получает общий.
const own = { rate: 1.12, pitch: 2, linked: true, reverb: 0, eq: null }

vi.mock('../lib/api', () => ({
  api: {
    trackSound: vi.fn(async (ref: string) => (ref === 'a' ? own : null)),
    setTrackSound: vi.fn(async () => {}),
    setSetting: vi.fn(async () => {}),
    getSetting: vi.fn(async () => null),
  },
}))

import { api } from '../lib/api'
import { tempo } from './tempo.svelte'
import { ownSound } from './blend/player-host'

const flush = () => new Promise((r) => setTimeout(r, 0))

describe('tempo.nextSound', () => {
  beforeEach(async () => {
    tempo.trackChanged(null)
    tempo.setKeep(true)
    tempo.setLinked(true)
    tempo.setRate(1)
    tempo.setPitch(0)
    await flush()
  })

  it('без своего звука — текущие значения', () => {
    tempo.setRate(1.25)
    expect(tempo.nextSound).toEqual({ rate: 1.25, pitch: 0, linked: true })
  })

  it('у A «Для этого трека» x1.12 — следующий получает общий звук, не трековый', async () => {
    tempo.setRate(1)
    tempo.trackChanged('x')
    tempo.trackChanged('a')
    await flush()
    expect(tempo.perTrack).toBe(true)
    expect(tempo.rate).toBe(1.12)
    expect(tempo.nextSound).toEqual({ rate: 1, pitch: 0, linked: true })
    // сведение: B без своего звука получает именно это
    expect(ownSound(null, tempo.keep, tempo.nextSound)).toEqual({ rate: 1, pitch: 0, linked: true })
  })

  it('готовый звук B применяется при передаче синхронно и не перечитывается', () => {
    const calls = vi.mocked(api.trackSound).mock.calls.length
    tempo.trackChanged('b', { ...own, rate: 0.85 })
    expect(tempo.perTrack).toBe(true)
    expect(tempo.rate).toBe(0.85)
    expect(vi.mocked(api.trackSound).mock.calls).toHaveLength(calls)
  })

  it('устаревший ответ A не меняет A после A→B→A и новой ручной скорости', async () => {
    let oldA!: (sound: typeof own) => void
    vi.mocked(api.trackSound).mockImplementationOnce(() => new Promise(resolve => { oldA = resolve }))
    tempo.trackChanged('a')
    tempo.trackChanged('b', null)
    tempo.trackChanged('a', { ...own, rate: 0.85 })
    tempo.setRate(2)
    oldA(own)
    await flush()
    expect(tempo.rate).toBe(2)
  })

  it('ответ текущего трека не перетирает ручную скорость, заданную пока его искали', async () => {
    let reply!: (sound: typeof own) => void
    vi.mocked(api.trackSound).mockImplementationOnce(() => new Promise(resolve => { reply = resolve }))
    tempo.trackChanged('a')
    tempo.setRate(2)
    reply(own)
    await flush()
    expect(tempo.rate).toBe(2)
  })

  it('без «Сохранять для след. треков» — 1× и тон 0, связь тона остаётся', async () => {
    tempo.setRate(1.3)
    tempo.setKeep(false)
    expect(tempo.nextSound).toEqual({ rate: 1, pitch: 0, linked: true })
    tempo.setLinked(false)
    expect(tempo.nextSound.linked).toBe(false)
  })
})

it('комната не сбрасывает разовую скорость и не пишет поправки в предыдущий трек', async () => {
  tempo.trackChanged('personal', null)
  tempo.setKeep(false)
  tempo.setLinked(false)
  tempo.setRate(1.23)
  tempo.setPitch(3)
  tempo.trackChanged('personal-room', null)
  tempo.setRate(1.23)
  tempo.setPitch(3)
  tempo.setPerTrack(true)
  tempo.setRate(0.75)
  tempo.enterRoom()
  expect([tempo.rate,tempo.pitch,tempo.perTrack,tempo.hasTrack]).toEqual([1.23,3,false,false])
  vi.mocked(api.setTrackSound).mockClear()
  tempo.setReverbOn(true)
  tempo.enterRoom()
  tempo.trackChanged('personal-room',null)
  expect([tempo.rate,tempo.pitch]).toEqual([1.23,3])
  expect(api.setTrackSound).not.toHaveBeenCalled()
})

it('запоздалое чтение личного звука не меняет комнату', async () => {
  let deliver!: (sound: typeof own) => void
  vi.mocked(api.trackSound).mockImplementationOnce(() => new Promise(r => {deliver = r}))
  tempo.trackChanged('pending-track')
  tempo.enterRoom()
  deliver(own)
  await flush()
  expect(tempo.perTrack).toBe(false)
  expect(tempo.hasTrack).toBe(false)
})
