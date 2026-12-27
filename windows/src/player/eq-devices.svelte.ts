// Локальная настройка эквалайзера. Карта выходов не входит в настройки, экспорт или синхронизацию.
export const DEVICE_PROFILES = ['phones', 'speaker', 'car'] as const
export type DeviceProfile = typeof DEVICE_PROFILES[number]
type Curves = Partial<Record<DeviceProfile, number[]>>
type Link = [string, DeviceProfile]
type Store = { curves: Curves; links: Link[] }

const profile = (value: unknown): value is DeviceProfile => DEVICE_PROFILES.some(id => id === value)
const curve = (gains: unknown): gains is number[] =>
  Array.isArray(gains) && gains.length === 12 && gains.every(v => Number.isFinite(v) && Math.abs(v) <= 12)
const output = (id: unknown): id is string => typeof id === 'string' && !!id && id.length <= 512 &&
  !['default', 'communications'].includes(id)

function keyFor(server: string, owner: string | null) {
  if (!owner) return null
  if (owner === 'local') return 'sonar:eq:devices:v1:guest'
  try {
    const url = new URL(server)
    return ['http:', 'https:'].includes(url.protocol)
      ? 'sonar:eq:devices:v1:' + JSON.stringify([url.origin, owner]) : null
  } catch { return null }
}

function load(key: string | null): Store {
  const value: Store = { curves: {}, links: [] }
  if (key) try {
    const parsed = JSON.parse(localStorage.getItem(key) ?? 'null')
    for (const id of DEVICE_PROFILES) {
      const gains = parsed?.curves?.[id]
      if (curve(gains)) value.curves[id] = gains
    }
    if (Array.isArray(parsed?.links)) for (const link of parsed.links) {
      if (!Array.isArray(link) || link.length !== 2) continue
      const [route, id] = link
      if (output(route) && profile(id) && value.curves[id]) value.links.push([route, id])
    }
  } catch { /* повреждённый профиль не влияет на звук */ }
  return value
}

export class EqDevices {
  private key = $state<string | null>(null)
  private epoch = -1
  private route = $state<string | null>(null)
  private store = $state.raw<Store>({ curves: {}, links: [] })
  active = $state<DeviceProfile | null>(null)
  ready = $derived(!!this.key)
  canLink = $derived(!!this.route && this.ready)
  bound = $derived(this.store.links.find(([route]) => route === this.route)?.[1] ?? null)
  gains = $derived(this.active ? this.store.curves[this.active] : undefined)

  constructor(private changed: (ownerChanged: boolean) => void) {}

  sync(server: string, owner: string | null, epoch: number, sink: string | null) {
    const key = keyFor(server, owner)
    const route = output(sink) ? sink : null
    const reset = key !== this.key || this.epoch !== epoch
    if (!reset && this.route === route) return
    const before = this.active
    if (reset) {
      this.key = key
      this.epoch = epoch
      this.store = load(key)
    }
    this.route = route
    this.active = this.bound
    if (reset || before !== this.active) this.changed(reset)
  }

  has(id: DeviceProfile) { return !!this.store.curves[id] }

  private write(value: Store) {
    if (!this.key) return false
    try { localStorage.setItem(this.key, JSON.stringify(value)) }
    catch { return false }
    this.store = value
    return true
  }

  save(id: DeviceProfile, gains: readonly number[]) {
    if (!profile(id) || !curve(gains)) return false
    if (!this.write({ ...this.store, curves: { ...this.store.curves, [id]: [...gains] } })) return false
    this.select(id)
    return true
  }

  select(id: DeviceProfile | null) {
    if (id !== null && !this.has(id)) return
    this.active = id
    this.changed(false)
  }

  link(id: DeviceProfile | null) {
    if (!this.route || (id && !this.has(id))) return false
    const links = this.store.links.filter(([route]) => route !== this.route)
    if (id) links.push([this.route, id])
    return this.write({ curves: this.store.curves, links })
  }

  unlinkAll() { return this.write({ curves: this.store.curves, links: [] }) }
  linkedCount = $derived(this.store.links.length)
}
