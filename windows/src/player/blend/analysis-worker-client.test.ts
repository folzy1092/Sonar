import { expect, it, vi } from 'vitest'
import { WorkerClient } from './analysis-worker-client'

function fake() {
  return { postMessage: vi.fn(), terminate: vi.fn(), onmessage: null } as unknown as Worker
}

it('отмена дорогого анализа сохраняет каналы второго трека и заменяет только занятый воркер', async () => {
  const a = fake(), b = fake()
  const create = vi.fn().mockReturnValueOnce(a).mockReturnValueOnce(b)
  const client = new WorkerClient(create)
  const first = new AbortController()
  const second = new AbortController()
  const dropped = client.run('a', [], first.signal)
  const channels = [new Float32Array(5)]
  const result = client.run('b', channels, second.signal)
  await Promise.resolve()
  expect(a.postMessage).toHaveBeenCalledTimes(1)
  expect(b.postMessage).not.toHaveBeenCalled()
  first.abort()
  await expect(dropped).rejects.toMatchObject({name:'AbortError'})
  expect(a.terminate).toHaveBeenCalledOnce()
  expect(b.postMessage).toHaveBeenCalledWith({ref:'b', id:2, channels}, [channels[0].buffer])
  b.onmessage!(new MessageEvent('message', {data:{id:2,result:{ref:'b'}}}))
  expect(await result).toEqual({ref:'b'})
  second.abort()
  expect(b.terminate).not.toHaveBeenCalled()
})

it('снятый запрос не создаёт воркер', async () => {
  const create = vi.fn()
  const job = new AbortController()
  job.abort()
  await expect(new WorkerClient(create).run('a', [], job.signal)).rejects.toMatchObject({ name:'AbortError' })
  expect(create).not.toHaveBeenCalled()
})
