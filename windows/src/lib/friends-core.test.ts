import { describe, expect, it } from 'vitest'
import { cleanNick, fromServerProfile, livePosition, relationButton } from './friends-core'

describe('друзья: кнопка отношения', () => {
  it('по состоянию', () => {
    expect(relationButton({ relation: 'none', request_id: null, mutual: 0, can_request: true })?.action).toBe('send')
    expect(relationButton({ relation: 'none', request_id: null, mutual: 0, can_request: false })?.action).toBeNull()
    expect(relationButton({ relation: 'pending_out', request_id: 'fr_1', mutual: 0 })?.label).toBe('Запрос отправлен')
    expect(relationButton({ relation: 'pending_in', request_id: 'fr_1', mutual: 0 })?.action).toBe('accept')
    expect(relationButton({ relation: 'friend', request_id: null, mutual: 2 })?.label).toBe('В друзьях')
    expect(relationButton({ relation: 'self', request_id: null, mutual: null })).toBeNull()
    expect(relationButton(null)).toBeNull()
  })
})

describe('друзья: ответ сервера', () => {
  it('скрытые разделы (null) → пустые, поля друзей сохраняются', () => {
    const p = fromServerProfile({ username: 'mira', display_name: 'Mira', likes: null, playlists: null, stats: null, private: ['likes'], friends: { count: 1, users: [] }, mutual: 3 })
    expect(p.likes).toEqual({ count: 0, tracks: [] })
    expect(p.playlists).toEqual([])
    expect(p.private).toEqual(['likes'])
    expect(p.mutual).toBe(3)
  })

  it('позиция трека друга досчитывается и не выходит за длину', () => {
    expect(livePosition({ position_ms: 1000, updated_at: 10_000 }, 12_000, 500)).toBe(3500)
    expect(livePosition({ position_ms: 1000, updated_at: 10_000, duration_ms: 2000 }, 12_000)).toBe(2000)
  })

  it('ник без «@»', () => {
    expect(cleanNick(' @Mira ')).toBe('mira')
  })
})
