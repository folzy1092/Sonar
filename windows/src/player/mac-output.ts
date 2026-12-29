import { invoke } from '@tauri-apps/api/core'
import { listen } from '@tauri-apps/api/event'
import { isMac } from '../lib/desktop-platform'
import { isTauri } from '../lib/tauri'

type Device = { id: string; label: string; primary: boolean }
type Signal = 'devices' | 'sleep' | 'wake'
export const nativeMacAudio = isMac && isTauri
export const macOutputs = () => invoke<Device[]>('mac_outputs')

// Узел нужен только при явном выборе выхода в Sonar. Системный маршрут обходится
// без IPC. Выход процессора в WebKit всегда молчит, в Core Audio уходит стерео.
export const OUTPUT_WORKLET = `
class SonarOutput extends AudioWorkletProcessor {
  constructor() {
    super()
    this.offset = this.tail = 0
    this.data = new Float32Array(2049)
    this.active = false
  }
  process(inputs) {
    const [l, r = l] = inputs[0]
    if (!l && !this.tail && !this.offset) return true
    for (let i = 0, n = l ? l.length : 128; i < n; i++) {
      const a = l ? l[i] : 0, b = r ? r[i] : 0
      if (a || b) this.active = true
      this.data[++this.offset] = a
      this.data[++this.offset] = b
      if (this.offset === 2048) {
        if (this.active || this.tail) {
          this.tail = this.active ? 2 : this.tail - 1
          this.port.postMessage(this.data.buffer, [this.data.buffer])
          this.data = new Float32Array(2049)
        }
        this.offset = 0
        this.active = false
      }
    }
    return true
  }
}
registerProcessor('sonar-output', SonarOutput)
`

export function macDeviceList(devices: Device[]) {
  const main = devices.find(d => d.primary)
  return [{ kind:'audiooutput' as const, deviceId:'default', groupId:main?.id ?? '' },
    ...devices.map(d => ({ kind:'audiooutput' as const, deviceId:d.id, groupId:d.id }))]
}

// Единственный модуль на контекст. Старый вывод остаётся активным до подтверждения нового.
export class MacOutput extends EventTarget {
  readonly input: GainNode
  sinkId = ''
  private node?: AudioWorkletNode
  private registered = false
  private serial?: number
  private ended = false
  private subscriptions: Promise<() => void>[]
  private packets: ArrayBuffer[] = []
  private sending = false
  private scan = 0

  constructor(private ctx: AudioContext, private signal: (kind: Signal) => void) {
    super()
    this.input = ctx.createGain()
    this.input.connect(ctx.destination)
    this.subscriptions = [
      listen<Signal>('mac:audio', e => {
        if (this.ended) return
        if (e.payload !== 'sleep') this.dispatchEvent(new Event('devicechange'))
        this.signal(e.payload)
      }),
      listen<number>('mac:output-error', e => this.failed(e.payload)),
    ]
  }

  async enumerateDevices() {
    const ticket = ++this.scan, id = this.sinkId, serial = this.serial
    const devices = macDeviceList(await macOutputs())
    // HAL-запросы теперь идут в фоне и могут завершиться не по порядку. Старый
    // снимок не должен остановить ту же гарнитуру после переподключения или нового выбора.
    if (ticket === this.scan && serial === this.serial && id && id === this.sinkId
      && !devices.some(d => d.deviceId === id)) this.failed(serial)
    return devices
  }

  private async processor() {
    if (this.node) return this.node
    if (!this.registered) {
      const url = URL.createObjectURL(new Blob([OUTPUT_WORKLET], { type: 'application/javascript' }))
      try {
        await this.ctx.audioWorklet.addModule(url)
        this.registered = true
      } finally { URL.revokeObjectURL(url) }
    }
    if (this.ended) throw Error('AudioContext')
    const node = new AudioWorkletNode(this.ctx, 'sonar-output', {
      numberOfInputs: 1, numberOfOutputs: 1, outputChannelCount: [2],
      channelCount: 2, channelCountMode: 'explicit',
    })
    node.port.onmessage = ({ data }: MessageEvent<ArrayBuffer>) => {
      if (!this.serial || this.ended) return
      // Зависший WebView не должен воспроизводить старую музыку после паузы.
      if (this.packets.length >= 4) this.packets.shift()
      this.packets.push(data)
      void this.drain()
    }
    node.onprocessorerror = () => {
      this.failed(this.serial)
      node.port.close()
      this.node = undefined
    }
    this.node = node
    return node
  }

  private async drain() {
    if (this.sending) return
    this.sending = true
    try {
      while (this.serial && this.packets.length) {
        const serial = this.serial
        const packet = this.packets.shift()!
        new DataView(packet).setUint32(0, serial, true)
        try { await invoke('mac_output_pcm', new Uint8Array(packet)) }
        catch { this.failed(serial) }
      }
    } finally { this.sending = false }
  }

  private failed(serial?: number) {
    if (!serial || serial !== this.serial || this.ended) return
    this.sinkId = ''
    // OutputDevice приостанавливает обе деки и отменяет отложенные переходы синхронно.
    this.dispatchEvent(new Event('sinkchange'))
    this.reset()
    this.input.connect(this.ctx.destination)
  }

  private reset() {
    this.input.disconnect()
    this.node?.disconnect()
    this.packets.length = 0
    if (this.serial) void invoke('mac_close_output', { serial: this.serial }).catch(() => {})
    this.serial = undefined
  }

  async setSinkId(id: string) {
    if (this.ended) throw Error('AudioContext')
    if (id === this.sinkId) return
    if (!id) {
      this.reset()
      this.input.connect(this.ctx.destination)
    } else {
      const node = await this.processor()
      const serial = await invoke<number>('mac_open_output', { id, rate: this.ctx.sampleRate })
      if (this.ended) {
        await invoke('mac_close_output', { serial })
        throw Error('AudioContext')
      }
      this.reset()
      this.serial = serial
      this.input.connect(node)
      node.connect(this.ctx.destination)
    }
    this.sinkId = id
    this.dispatchEvent(new Event('sinkchange'))
  }

  dispose() {
    this.ended = true
    this.reset()
    this.node?.port.close()
    for (const sub of this.subscriptions) void sub.then(stop => stop()).catch(() => {})
  }
}
