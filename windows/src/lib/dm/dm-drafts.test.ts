import { expect, it } from 'vitest'
import { ChatDrafts } from './dm-drafts.svelte'

it('хранит черновик на время комнаты отдельно для каждого диалога и сеанса', () => {
  const store = new ChatDrafts()
  const a = store.forThread('me', 1, 'a')
  a.text = 'полстроки'
  a.replyTo = 'reply'
  a.attached = [{ kind: 'track', ref: 'sc:1', title: 'A', artist: 'B', cover_url: null }]
  expect(store.forThread('me', 1, 'b').text).toBe('')
  expect(store.forThread('me', 1, 'a')).toBe(a)
  expect(store.forThread('me', 2, 'a').text).toBe('')
  expect(store.forThread('other', 2, 'a').attached).toEqual([])
  expect(store.forThread('me', 3, 'a').replyTo).toBeNull()
})

it('ошибка отправки попадает только в исходный чат и не затирает новую попытку', () => {
  const store = new ChatDrafts()
  const a = store.forThread('me', 1, 'a')
  a.text = 'один'
  const restore = a.sending()
  const b = store.forThread('me', 1, 'b')
  restore()
  expect(a.text).toBe('один')
  expect(b.text).toBe('')
  const old = a.sending()
  a.text = 'два'
  const recent = a.sending()
  old()
  expect(a.text).toBe('')
  recent()
  expect(a.text).toBe('два')
  const pending = a.sending()
  a.replyTo = 'другое'
  pending()
  expect(a.text).toBe('')
})
