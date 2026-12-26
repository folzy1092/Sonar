import { describe, expect, it, vi } from 'vitest'
import { Router } from './router.svelte'

vi.mock('../lib/actions', () => ({ action: vi.fn() }))

describe('возврат из комнаты', () => {
  it('возвращается в исходный диалог ровно один раз', () => {
    const r = new Router()
    r.go('social', 'chat')
    r.roomFromChat('thread', 8)
    r.finishRoom('thread', 8)
    expect(r.key).toBe('social:chat')
    r.back()
    expect(r.key).toBe('home:')
    r.forward()
    expect(r.key).toBe('social:chat')
    expect(r.canGoForward).toBe(false)
  })

  it.each([['', 8], ['other', 8], ['thread', 9]] as const)('чужой диалог или сессия %s %s', (id, session) => {
    const r = new Router()
    r.go('social', 'chat')
    r.roomFromChat('thread', 8)
    r.finishRoom(id, session)
    expect(r.page).toBe('community')
    r.back()
    expect(r.page).toBe('home')
  })

  it('не уводит из поиска, вычищает обе стороны истории', () => {
    const r = new Router()
    r.go('social')
    r.go('search', 'abc')
    r.go('social', 'room')
    r.back()
    r.finishRoom('', 1)
    expect(r.key).toBe('search:abc')
    expect(r.canGoForward).toBe(false)
    r.back()
    expect(r.page).toBe('home')
  })

  it('прямой вход и переход из сообщества не дублируют историю', () => {
    const r = new Router()
    r.go('community')
    r.go('social', 'room')
    r.finishRoom('', 1)
    expect(r.page).toBe('community')
    r.back()
    expect(r.page).toBe('home')
    r.forward()
    expect(r.canGoForward).toBe(false)
  })
})
