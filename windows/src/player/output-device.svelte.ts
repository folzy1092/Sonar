/** Устройство считается выбранным только после подтверждения audio context.
 * Идентификаторы групп живут в памяти до закрытия графа. */
type OutputGraph = EventTarget & {
  readonly sinkId?: unknown
  setSinkId?: (value: string) => Promise<void>
}
type Devices = EventTarget & { enumerateDevices: () => Promise<readonly Pick<MediaDeviceInfo,'kind'|'deviceId'|'groupId'>[]> }

export class OutputDevice {
  current = $state<string | null>(null)
  supported = $state(false)
  pending = $state(false)
  issue = $state<'lost'|'failed'|null>(null)
  revision = $state(0)
  private graph?: OutputGraph
  private devices?: Devices
  private expected: string | undefined
  private defaultGroup = ''
  private observed = false
  private scan = 0
  private operation = 0

  constructor(private readonly pause: () => void) {}

  attach(graph: OutputGraph, devices?: Devices) {
    this.detach()
    this.graph = graph
    this.devices = devices
    this.supported = typeof graph.setSinkId === 'function'
    this.current = typeof graph.sinkId === 'string' ? graph.sinkId : ''
    graph.addEventListener('sinkchange', this.changed)
    devices?.addEventListener('devicechange', this.inspect)
    void this.inspect()
  }

  detach() {
    this.operation++
    this.scan++
    this.graph?.removeEventListener('sinkchange', this.changed)
    this.devices?.removeEventListener('devicechange', this.inspect)
    this.graph = this.devices = this.expected = undefined
    this.current = this.issue = null
    this.defaultGroup = ''
    this.pending = this.observed = this.supported = false
  }

  private lost(current: string | null) {
    this.current = current
    this.observed = false
    this.issue = 'lost'
    this.revision++
    this.pause()
  }

  private changed = () => {
    const id = this.graph?.sinkId
    if (typeof id !== 'string' || id === this.current || id === this.expected) return
    this.lost(id)
    void this.inspect()
  }

  refresh() { return this.inspect() }

  private inspect = async () => {
    if (!this.devices) return
    const ticket = ++this.scan
    try {
      const all = await this.devices.enumerateDevices()
      if (ticket !== this.scan) return
      const outputs = all.filter(d => d.kind === 'audiooutput')
      const group = outputs.find(d => d.deviceId === 'default')?.groupId ?? ''
      const previous = this.defaultGroup
      this.defaultGroup = group
      if (this.current === '') {
        if (previous && previous !== group) this.lost('')
      } else if (this.current && outputs.some(d => d.deviceId === this.current)) {
        this.observed = true
      } else if (this.observed) {
        this.lost(null)
      }
    } catch { /* отсутствие разрешения не подтверждает отключение */ }
  }

  async choose(id: string) {
    const graph = this.graph
    if (!graph?.setSinkId || this.pending) return false
    const operation = ++this.operation
    this.scan++
    this.revision++
    this.pending = true
    this.expected = id
    try {
      await graph.setSinkId(id)
      if (operation !== this.operation) return false
      const confirmed = typeof graph.sinkId === 'string' ? graph.sinkId : id
      if (confirmed !== id) {
        if (confirmed !== this.current) this.lost(confirmed)
        else this.issue = 'failed'
        return false
      }
      this.current = id
      this.observed = !!id
      this.issue = null
      return true
    } catch {
      if (operation === this.operation) {
        this.issue = 'failed'
        this.changed()
      }
      return false
    } finally {
      if (operation === this.operation) {
        this.pending = false
        this.expected = undefined
        void this.inspect()
      }
    }
  }
}
