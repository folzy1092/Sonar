import { beforeEach, describe, expect, it, vi } from 'vitest'
import type { InboxAnswer, InboxItem } from './inbox-core'
import { inbox } from './inbox.svelte'

const calls = vi.hoisted(() => ({
  listen: vi.fn(), server: vi.fn(), queue: vi.fn(), fill: vi.fn(), resolve: vi.fn(), toast: vi.fn(),
  account: { sessionGeneration: 1, signedIn:true, user:{ id:'id1', username:'fixture' } },
  offline: { on:false }, removed: new Set<string>(),
}))
vi.mock('@tauri-apps/api/event', () => ({listen:calls.listen}))
vi.mock('./account.svelte', () => ({ account:calls.account }))
vi.mock('./offline.svelte', () => ({ offline:calls.offline }))
vi.mock('./removed-tracks.svelte', () => ({ removedTracks:{ refs:calls.removed } }))
vi.mock('./api', () => ({ api:{ fillTracks:calls.fill, resolveLink:calls.resolve }, errorText: String }))
vi.mock('./server-api', () => ({ serverApi:calls.server }))
vi.mock('./tauri', () => ({ isTauri:true }))
vi.mock('./toast.svelte', () => ({ toast:{ show:calls.toast } }))
vi.mock('./settings.svelte', () => ({ settings:{ get:()=>false } }))
vi.mock('./i18n.svelte', () => ({ t:(s:string)=>s }))
vi.mock('../player/player.svelte', () => ({ player:{ addToQueue:calls.queue } }))

const card = { ref:'sc:585', title:'Копия', artist:'Север', cover_url:null }
const fresh = { ...card, title:'Проверенная версия', available:true }
const item: InboxItem = { id:'s', kind:'suggestion', from:{username:'test',display_name:'A'},
  track:card, created_at:Date.now(), updated_at:Date.now(), emoji:null, answer:null }
beforeEach(() => {
  vi.resetAllMocks()
  calls.account.user.id = 'id1'
  calls.account.sessionGeneration = 1
  calls.offline.on = false
  calls.removed.clear()
  inbox.items = [item]
  calls.server.mockImplementation(async (_m,_p,{action}:{action:InboxAnswer})=>({...item, answer:action, updated_at:Date.now()+1}))
  calls.fill.mockResolvedValue({tracks:[]})
})

describe('R07 · предложение трека', () => {
  it.each(['next', 'queue'] as const)('недоступная карточка не отправляет ответ %s и не меняет очередь', async action => {
    await inbox.answer(item, action)
    expect(calls.server).not.toHaveBeenCalled()
    expect(calls.queue).not.toHaveBeenCalled()
    expect(inbox.waiting.length).toBe(1)
    expect(inbox.items[0].answer).toBeNull()
    expect(calls.toast).toHaveBeenCalledWith('Объект больше недоступен')
  })

  it('чужая версия, недоступная версия или удалённый ref не считаются подтверждением', async () => {
    for (const row of [{...fresh,ref:'sc:999'}, {...fresh,available:false}]) {
      calls.fill.mockResolvedValueOnce({tracks:[row]})
      await inbox.answer(item,'next')
    }
    calls.removed.add(card.ref)
    await inbox.answer(item, 'queue')
    expect(calls.server).not.toHaveBeenCalled()
    expect(calls.queue).not.toHaveBeenCalled()
  })

  it('ставит ровно один подтверждённый трек после ответа и игнорирует повтор с другого устройства', async () => {
    calls.fill.mockResolvedValue({tracks:[fresh]})
    await inbox.answer(item,'next')
    expect(calls.queue).toHaveBeenCalledExactlyOnceWith([fresh],true)
    inbox.items=[item]
    calls.server.mockResolvedValueOnce({...item, answer:'queue', repeat:true})
    await inbox.answer(item,'queue')
    expect(calls.queue).toHaveBeenCalledTimes(1)
  })

  it('отказ не зависит от доступности песни', async () => {
    await inbox.answer(item,'no')
    expect(calls.fill).not.toHaveBeenCalled()
    expect(calls.server).toHaveBeenCalledExactlyOnceWith('POST','suggestions/s/answer',{action:'no'})
    expect(calls.queue).not.toHaveBeenCalled()
  })

  it('поздний ответ после смены владельца и пропавшая карточка не меняют очередь', async () => {
    calls.fill.mockImplementationOnce(async () => { calls.account.sessionGeneration++; return {tracks:[fresh]} })
    await inbox.answer(item,'next')
    expect(calls.server).not.toHaveBeenCalled()
    inbox.items = [item]
    calls.fill.mockImplementationOnce(async () => { inbox.items=[]; return {tracks:[fresh]} })
    await inbox.answer(item,'next')
    expect(calls.server).not.toHaveBeenCalled()
    expect(calls.queue).not.toHaveBeenCalled()
  })

  it('смена id при том же имени во время ответа не переносит строку во входящие и очередь', async () => {
    calls.fill.mockResolvedValue({tracks:[fresh]})
    calls.server.mockImplementationOnce(async () => {
      calls.account.user.id = 'id2'
      return {...item,answer:'queue'}
    })
    await inbox.answer(item,'queue')
    expect(calls.queue).not.toHaveBeenCalled()
    expect(inbox.items).toEqual([])
    inbox.items = [item]
    expect(inbox.waiting.length).toBe(1)
    calls.account.sessionGeneration++
    expect(inbox.items).toEqual([])
    expect(inbox.waiting).toEqual([])
  })
})

it('одна пара подписок при повторном открытии, без поздней подписки после закрытия', async () => {
  vi.useFakeTimers()
  let count = 0
  calls.listen.mockImplementation(async () => {
    ++count
    return () => --count
  })
  calls.server.mockResolvedValue({items:[]})
  try {
    for (let i = 0; i < 100; i++) {
      calls.account.sessionGeneration++
      await Promise.all([inbox.listenGlobal(), inbox.listenGlobal()])
      expect(count).toBe(2)
      expect(vi.getTimerCount()).toBe(1)
      inbox.stopGlobal()
      expect(count).toBe(0)
      expect(vi.getTimerCount()).toBe(0)
    }
    const connecting = inbox.listenGlobal()
    inbox.stopGlobal()
    await connecting
    expect(count).toBe(0)
    expect(vi.getTimerCount()).toBe(0)
  } finally {
    vi.useRealTimers()
  }
})

it('R06 не возвращает скрытое предложение после запоздалого ответа сервера', async () => {
  let finish!: (value: InboxItem) => void
  calls.fill.mockResolvedValue({ tracks: [fresh] })
  calls.server.mockImplementationOnce(() => new Promise<InboxItem>(done => { finish = done }))
  const sending = inbox.answer(item, 'next')
  await vi.waitFor(() => expect(finish).toBeTypeOf('function'))
  calls.server.mockRejectedValue(new Error('offline'))
  inbox.forgetPeer('test')
  finish({ ...item, answer: 'next' })
  await sending
  expect(inbox.items).toEqual([])
  expect(calls.queue).not.toHaveBeenCalled()
})
