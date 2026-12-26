import type { api } from '../../lib/api'

type Client = Pick<typeof api, 'syncStatus' | 'syncNow'>
const categories = ['library', 'plays', 'images'] as const
export type Category = (typeof categories)[number]
export type SyncResult = 'failed' | 'pending' | 'more' | 'unconfirmed' | 'complete'

type View =
  | { state: 'checking' | 'other_owner' | 'unavailable' }
  | { state: 'ready'; lastSuccessMs: number | null; pending: { category: Category; count: number }[] }

/** Окно настроек показывает только данные активного входа. Метка обмена остаётся внутри модели. */
export class SyncStatus {
  view = $state.raw<View>({ state: 'checking' })
  busy = $state<Category | 'all' | null>(null)
  private session = ''
  private request = 0
  private reading = false

  constructor(
    private readonly client: Client,
    private readonly online: () => boolean,
    private readonly owner: () => string | undefined,
    private readonly notify: (result: SyncResult) => void,
  ) {}

  reset() {
    this.request++
    this.reading = false
    this.session = ''
    this.busy = null
    this.view = { state: 'checking' }
  }

  /** Чтение из локальной базы разрешено и в офлайне. */
  async refresh() {
    if (this.busy || this.reading) return
    await this.read(++this.request)
  }

  private async read(id: number) {
    this.reading = true
    const result = await this.client.syncStatus().catch(() => null)
    if (id !== this.request) return
    this.reading = false
    this.session = ''
    const stamp = this.owner()
    if (result?.state === 'other_owner') {
      this.view = { state: 'other_owner' }
    } else if (result?.state === 'ready' && /^v2-[0-9a-f]+$/i.test(result.session) && (!stamp || stamp === result.session)) {
      this.session = result.session
      const pending = categories
        .map(category => ({ category, count: result[category] }))
        .filter(row => Number.isSafeInteger(row.count) && row.count > 0)
      const time = result.lastSuccessMs
      this.view = {
        state: 'ready', pending,
        lastSuccessMs: typeof time === 'number' && time > 0 && Number.isFinite(new Date(time).getTime()) ? time : null,
      }
    } else {
      this.view = { state: 'unavailable' }
    }
  }

  /** Отложенный клик со старой строки не повторяет одноимённую категорию нового входа. */
  action(shown: View, only?: Category) {
    return () => { if (shown === this.view) void this.run(only) }
  }

  async run(only?: Category) {
    if (!this.online() || this.busy || this.view.state !== 'ready' || !this.session) return
    if (only && !this.view.pending.some(row => row.category === only)) return
    const session = this.session
    const stamp = this.owner()
    if (stamp && stamp !== session) {
      this.reset()
      return this.refresh()
    }
    // Уже отправленный фоновый запрос статуса не должен затереть результат ручного обмена.
    const id = ++this.request
    this.busy = only ?? 'all'
    const report = await this.client.syncNow(only, session).catch(() => null)
    if (id !== this.request) return
    await this.read(id)
    if (id !== this.request) return
    this.busy = null
    if (!this.online() || this.view.state !== 'ready' || this.session !== session) return
    const pending = this.view.pending.some(row => !only || row.category === only)
    if (!report) this.notify('failed')
    else if ((report.unconfirmed ?? 0) > 0) this.notify('unconfirmed')
    else if (!pending && ((only === 'images' && !report.pulled) || (only === 'plays' && !report.plays))) this.notify('unconfirmed')
    else if (report.more && (!only || only === 'library')) this.notify('more')
    else this.notify(pending || (report.remaining ?? 0) > 0 ? 'pending' : 'complete')
  }
}
