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

it('после тайм-аута повторяет id только для исходного содержимого и до первого успеха', () => {
  const draft = new ChatDrafts().forThread('me', 1, 'a')
  let count = 0
  const create = () => 'm_' + ++count
  draft.text = 'первое'
  const first = draft.submission(draft.text, [], create)
  draft.sending(first)()
  expect(draft.submission(draft.text, [], create)).toEqual(first)
  expect(draft.submission('первое!', [], create).id).not.toBe(first.id)
  draft.replyTo = 'other'
  expect(draft.submission(draft.text, [], create).id).not.toBe(first.id)
  draft.replyTo = null
  expect(draft.submission(draft.text, [{kind:'track',ref:'sc:3',title:'A',artist:'B',cover_url:null}], create).id).not.toBe(first.id)
  draft.sending(first)
  expect(draft.submission('первое', [], create).id).not.toBe(first.id)
})

it('поздний отказ не восстанавливает удалённый текст и не очищает заново набранный', () => {
  const draft = new ChatDrafts().forThread('me', 1, 'a')
  draft.text = 'один'
  const failed = draft.sending()
  draft.text = 'пишу'
  draft.text = ''
  failed()
  expect(draft.text).toBe('')
  draft.text = 'один'
  const late = draft.sending()
  draft.text = 'один'
  late()
  expect(draft.text).toBe('один')
})
