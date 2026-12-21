import { beforeEach, expect, it, vi } from 'vitest'

vi.mock('../lib/actions', () => ({ action: vi.fn() }))
let router: typeof import('./router.svelte').router

beforeEach(async () => {
  vi.resetModules()
  router = (await import('./router.svelte')).router
})

it('из диалога возвращает в него, без ещё одной комнаты по кнопке вперёд', () => {
  router.go('social', 'chat')
  router.openRoom('dm-1')
  router.forgetRoom('dm-1')
  expect(router.key).toBe('social:chat')
  router.back()
  expect(router.page).toBe('home')
  router.forward()
  expect(router.canGoForward).toBe(false)
})

it('при удалённом диалоге и при прямом переходе возвращает в Сообщество', () => {
  router.go('social', 'chat')
  router.openRoom('gone')
  router.forgetRoom('another')
  expect(router.page).toBe('community')
  router.back()
  expect(router.page).toBe('home')
  router.go('social')
  router.forgetRoom()
  expect(router.page).toBe('community')
  router.back()
  expect(router.page).toBe('home')
})

it('закрытие в фоне сохраняет поиск и удаляет комнату из обеих сторон истории', () => {
  router.go('community')
  router.go('social')
  router.go('search', 'test')
  router.go('social', 'room')
  router.back()
  router.forgetRoom()
  expect(router.key).toBe('search:test')
  expect(router.canGoForward).toBe(false)
  router.back()
  expect(router.page).toBe('community')
  router.back()
  expect(router.page).toBe('home')
})

it('возврат из комнаты не создаёт вторую копию Сообщества после закрытия', () => {
  router.go('community')
  router.go('social', 'room')
  router.toCommunity()
  router.go('social', 'room')
  router.forgetRoom()
  router.back()
  expect(router.page).toBe('home')
})
