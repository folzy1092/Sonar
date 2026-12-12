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

  it('без «Сохранять для след. треков» — 1× и тон 0, связь тона остаётся', async () => {
    tempo.setRate(1.3)
    tempo.setKeep(false)
    expect(tempo.nextSound).toEqual({ rate: 1, pitch: 0, linked: true })
    tempo.setLinked(false)
    expect(tempo.nextSound.linked).toBe(false)
  })
})
