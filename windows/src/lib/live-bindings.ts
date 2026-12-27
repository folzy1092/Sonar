import { listen, type UnlistenFn } from '@tauri-apps/api/event'

/** Подписка принадлежит открывшему её окну, даже если нативный ответ пришёл после закрытия. */
export class LiveBindings {
  private current?: UnlistenFn[]

  async start(event: (payload: Record<string, unknown>) => void, connected?: () => void) {
    if (this.current) return undefined
    const stops: UnlistenFn[] = []
    this.current = stops
    const active = () => this.current === stops
    const own = async (pending: Promise<UnlistenFn>) => {
      const off = await pending
      if (active()) stops.push(off)
      else off()
    }
    try {
      await own(listen<Record<string, unknown>>('live-event', e => {
        if (active()) event(e.payload)
      }))
      if (active() && connected) {
        await own(listen<boolean>('live-state', e => {
          if (active() && e.payload === true) connected()
        }))
      }
      return active
    } catch {
      if (active()) this.stop()
      return undefined
    }
  }

  stop() {
    const stops = this.current
    this.current = undefined
    for (const off of stops ?? []) off()
  }
}
