import { expect, it, vi } from 'vitest'
import { OutputDevice } from './output-device.svelte'

class Graph extends EventTarget {
  sinkId = ''
  setSinkId = vi.fn(async (id: string) => {
    this.sinkId = id
    this.dispatchEvent(new Event('sinkchange'))
  })
}
class Devices extends EventTarget {
  group = 'phones'
  attached = true
  enumerateDevices = async () => [
    { kind:'audiooutput' as const, deviceId:'default', groupId:this.group },
    ...this.attached ? [{ kind:'audiooutput' as const, deviceId:'phones', groupId:'phones' }] : [],
  ]
  async change() {
    this.dispatchEvent(new Event('devicechange'))
    await Promise.resolve()
  }
}

it('T07 · отказ оставляет прежний выбор, пропажа наушников ставит на паузу без автозапуска', async () => {
  const pause = vi.fn(), output = new OutputDevice(pause), graph = new Graph(), devices = new Devices()
  output.attach(graph, devices)
  await output.choose('phones')
  expect(output.current).toBe('phones')
  graph.setSinkId.mockRejectedValueOnce(Error())
  expect(await output.choose('other')).toBe(false)
  expect(output.current).toBe('phones')
  expect(output.issue).toBe('failed')
  expect(pause).not.toHaveBeenCalled()
  devices.attached = false
  await devices.change()
  expect(pause).toHaveBeenCalledOnce()
  expect(output.issue).toBe('lost')
  expect(output.current).toBeNull()
  await devices.change()
  expect(pause).toHaveBeenCalledOnce()
  expect(await output.choose('')).toBe(true)
  expect(output.issue).toBeNull()
})

it('T07 · смена системного маршрута, чужое событие и уничтожение графа', async () => {
  const pause = vi.fn(), output = new OutputDevice(pause), graph = new Graph(), devices = new Devices()
  output.attach(graph, devices)
  await devices.change()
  expect(pause).not.toHaveBeenCalled()
  devices.group = 'speaker'
  await devices.change()
  expect(pause).toHaveBeenCalledOnce()
  graph.sinkId = 'phones'
  graph.dispatchEvent(new Event('sinkchange'))
  expect(pause).toHaveBeenCalledTimes(2)
  output.detach()
  graph.sinkId = ''
  graph.dispatchEvent(new Event('sinkchange'))
  await devices.change()
  expect(pause).toHaveBeenCalledTimes(2)
  expect(output.current).toBeNull()
})

it('T07 · не отправляет второй запрос до ответа, старый граф не меняет новый', async () => {
  const graph = new Graph(), output = new OutputDevice(vi.fn())
  let finish!: () => void
  graph.setSinkId.mockImplementationOnce(() => new Promise<void>(resolve => finish = resolve))
  output.attach(graph)
  const attempt = output.choose('phones')
  expect(output.pending).toBe(true)
  expect(await output.choose('other')).toBe(false)
  expect(graph.setSinkId).toHaveBeenCalledOnce()
  output.attach(new EventTarget())
  finish()
  expect(await attempt).toBe(false)
  expect(output.current).toBe('')
  expect(output.supported).toBe(false)
  expect(output.pending).toBe(false)
})
