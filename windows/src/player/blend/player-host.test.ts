import { describe, expect, it, vi } from 'vitest'
import { ownSound, createBlendHost } from './player-host'
import { pairNotes } from './pair-notes.svelte'

const cur = { rate: 0.85, pitch: -2, linked: false }

describe('ownSound — свой звук B так, как его применит tempo.trackChanged', () => {
  it('«Для этого трека» сохранён — берём его', () => {
    const s = { rate: 1.1, pitch: 1, linked: true, reverb: 0, eq: null }
    expect(ownSound(s as never, false, cur)).toEqual({ rate: 1.1, pitch: 1, linked: true })
  })

  it('без своего звука и без «Запомнить» — нейтраль, связь тона остаётся', () => {
    expect(ownSound(null, false, cur)).toEqual({ rate: 1, pitch: 0, linked: false })
  })

  it('с «Запомнить» — общий звук переходит на B', () => {
    expect(ownSound(null, true, cur)).toEqual(cur)
  })
})

it('F07 • задержка отпечатка не блокирует обычный план', async () => {
  vi.useFakeTimers()
  const bind = vi.spyOn(pairNotes, 'bind').mockReturnValue(new Promise(() => {}))
  try {
    const host = createBlendHost({} as never)
    const task = host.feedback!({} as never, {} as never)
    await vi.advanceTimersByTimeAsync(100)
    await expect(task).resolves.toBeUndefined()
  } finally {
    bind.mockRestore()
    vi.useRealTimers()
  }
})
