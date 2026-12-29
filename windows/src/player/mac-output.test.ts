import { afterEach, describe, expect, it, vi } from 'vitest'
import { MacOutput, macDeviceList, OUTPUT_WORKLET } from './mac-output'
import { OutputDevice } from './output-device.svelte'
import { desktopPlatform } from '../lib/desktop-platform'

const { invoke, listen } = vi.hoisted(() => ({ invoke: vi.fn(), listen: vi.fn() }))
vi.mock('@tauri-apps/api/core', () => ({ invoke }))
vi.mock('@tauri-apps/api/event', () => ({ listen }))

afterEach(() => {
  vi.resetAllMocks()
  vi.unstubAllGlobals()
})

const speakers = { id: 'speaker', label: 'Динамики', primary: true }
const phones = { id: 'pods', label: 'Наушники', primary: false }
function fixture() {
  const handlers = new Map<string, (e: { payload: unknown }) => void>()
  listen.mockImplementation(async (name: string, fn) => {
    handlers.set(name, fn)
    return () => handlers.delete(name)
  })
  let devices = [phones, speakers], serial = 0
  invoke.mockImplementation(async (name: string, args) => {
    if (name === 'mac_outputs') return devices
    if (name === 'mac_open_output') {
      if (!devices.some(d => d.id === args.id)) throw new Error()
      return ++serial
    }
  })
  const input = { connect: vi.fn(), disconnect: vi.fn() }
  const port = { close: vi.fn(), onmessage: (_: { data: ArrayBuffer }) => {} }
  vi.stubGlobal('AudioWorkletNode', class { port = port; connect = vi.fn(); disconnect = vi.fn() })
  const ctx = { destination: {}, createGain: () => input, audioWorklet: { addModule: vi.fn() }, sampleRate: 48000 }
  const signal = vi.fn(), pause = vi.fn()
  const graph = new MacOutput(ctx as unknown as AudioContext, signal)
  const output = new OutputDevice(pause)
  output.attach(graph, graph)
  return { input, graph, output, signal, handlers, pause, ctx, port, remove: () => { devices = [speakers] } }
}

describe('macOS · выход после Web Audio', () => {
  it('различает платформу системы и вид кнопок, не угадывает процессор', () => {
    expect(['MacIntel','MacArm64','Win32','Linux x86_64'].map(desktopPlatform)).toEqual(['macos','macos','windows','windows'])
    expect(macDeviceList([phones, speakers])[0]).toEqual({kind:'audiooutput',deviceId:'default',groupId:'speaker'})
  })

  it('подтверждает выбор, прежний маршрут сохраняет при ошибке, при потере устройства ставит на паузу', async () => {
    const { output, graph, pause, input, ctx, remove, handlers } = fixture()
    expect(await output.choose('pods')).toBe(true)
    expect(await output.choose('missing')).toBe(false)
    expect(output.current).toBe('pods')
    expect(pause).not.toHaveBeenCalled()
    remove()
    await output.refresh()
    expect(pause).toHaveBeenCalledOnce()
    expect(output.issue).toBe('lost')
    expect(output.current).toBe('')
    expect(input.connect).toHaveBeenLastCalledWith(ctx.destination)
    expect(invoke).toHaveBeenCalledWith('mac_close_output', { serial:1 })
    expect(await output.choose('')).toBe(true)
    expect(output.issue).toBeNull()
    graph.dispose()
    await Promise.resolve()
    expect(handlers.size).toBe(0)
  })

  it('не останавливает выбранный выход, если старый HAL-запрос вернулся после более нового', async () => {
    const { output, graph, pause } = fixture()
    await output.choose('pods')
    let resolveOld!: (devices: typeof speakers[]) => void
    invoke.mockImplementationOnce(() => new Promise(resolve => { resolveOld = resolve }))
    const old = graph.enumerateDevices()
    await graph.enumerateDevices()
    resolveOld([speakers])
    await old
    expect(graph.sinkId).toBe('pods')
    expect(output.current).toBe('pods')
    expect(pause).not.toHaveBeenCalled()
    graph.dispose()
  })

  it('не применяет старый снимок к новому подключению того же выхода', async () => {
    const { graph } = fixture()
    await graph.setSinkId('pods')
    let resolveOld!: (devices: typeof speakers[]) => void
    invoke.mockImplementationOnce(() => new Promise(resolve => { resolveOld = resolve }))
    const old = graph.enumerateDevices()
    await graph.setSinkId('speaker')
    await graph.setSinkId('pods')
    resolveOld([speakers])
    await old
    expect(graph.sinkId).toBe('pods')
    graph.dispose()
  })

  it('не передаёт пакеты при системном выводе и не применяет опоздавшую ошибку к другой очереди', async () => {
    const { output, graph, pause, handlers, port, ctx } = fixture()
    await output.choose('pods')
    await output.choose('speaker')
    handlers.get('mac:output-error')!({payload:1})
    expect(pause).not.toHaveBeenCalled()
    const packet = new ArrayBuffer(8196)
    port.onmessage({data:packet})
    expect(new DataView(packet).getUint32(0,true)).toBe(2)
    expect(ctx.audioWorklet.addModule).toHaveBeenCalledOnce()
    await output.choose('')
    port.onmessage({data:packet})
    expect(invoke.mock.calls.filter(([name]) => name === 'mac_output_pcm')).toHaveLength(1)
    graph.dispose()
  })

  it('сохраняет оба канала, дополняет короткий звук и не шлёт бесконечную тишину', () => {
    const send = vi.fn()
    class Processor { port = { postMessage: send } }
    let node!: { process: (inputs: Float32Array[][]) => boolean }
    new Function('AudioWorkletProcessor', 'registerProcessor', OUTPUT_WORKLET)(
      Processor, (_:string, C: new () => typeof node) => { node = new C() })
    const left = new Float32Array(128).fill(.25), right = new Float32Array(128).fill(-.5)
    node.process([[left, right]])
    for (let i=0; i<100; i++) node.process([[]])
    expect(send).toHaveBeenCalledTimes(3)
    const samples = new Float32Array(send.mock.calls[0][0])
    expect(samples.length).toBe(2049)
    expect([...samples.slice(0,5)]).toEqual([0,.25,-.5,.25,-.5])
  })
})
