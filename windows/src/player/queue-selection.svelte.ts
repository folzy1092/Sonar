import { player } from './player.svelte'
import type { QueueChange } from './queue-edit'
import type { QueueView } from './queue-view'
import { isRoomContext } from '../lib/rooms/room-context'

/** Выбор принадлежит открытому представлению очереди. Между экранами его не переносим. */
export class QueueSelection {
  enabled = $state(false)
  private chosen = $state.raw(new Set<number>())
  private anchor: number | null = null
  constructor(private view: () => QueueView, private showsAuto: () => boolean) {}
  entries = $derived.by(() => {
    if (!player.current || isRoomContext(player.context) || player.entryIds.length !== player.tracks.length) return []
    const { earlier, current, own, auto } = this.view()
    return [...earlier, ...(current ? [current] : []), ...own, ...(this.showsAuto() ? auto : [])].map(e => e.id)
  })
  mutable = $derived(new Set(player.editableEntries))
  private clearIds: ReadonlySet<number> = new Set()
  eligible = $derived(new Set(this.entries))
  selected = $derived(new Set([...this.chosen].filter(id => this.eligible.has(id))))
  canEdit = $derived(this.selected.size > 0 && [...this.selected].every(id => this.mutable.has(id)))
  target = $state.raw<{ target: number; after: boolean } | null>(null)
  confirm = $state(false)

  close = () => {
    this.chosen = new Set()
    this.clearIds = new Set()
    this.anchor = this.target = null
    this.confirm = this.enabled = false
  }

  toggle(id: number, shift: boolean) {
    if (!this.eligible.has(id)) return
    this.confirm = false
    const chosen = new Set(this.selected)
    const start = this.anchor === null ? -1 : this.entries.indexOf(this.anchor)
    if (shift && start !== -1) {
      const end = this.entries.indexOf(id)
      for (let i = Math.min(start, end); i <= Math.max(start, end); i++) chosen.add(this.entries[i])
    } else {
      this.anchor = id
      if (chosen.has(id)) chosen.delete(id)
      else chosen.add(id)
    }
    this.chosen = chosen
  }

  selectAll = () => {
    this.confirm = false
    this.anchor = null
    this.chosen = new Set(this.entries)
  }

  all = () => {
    this.confirm = false
    this.anchor = null
    this.chosen = this.selected.size === this.entries.length ? new Set() : new Set(this.entries)
  }

  apply(action: QueueChange) {
    if (this.canEdit && player.editUpcoming(this.selected, action)) this.close()
  }

  clear = () => {
    if (!this.mutable.size) return
    if (!this.confirm || this.clearIds.size !== this.mutable.size || [...this.clearIds].some(id => !this.mutable.has(id))) {
      // Подтверждение относится к конкретным будущим вхождениям. Обе активные деки защищены.
      this.clearIds = new Set(this.mutable)
      this.chosen = new Set(this.mutable)
      this.confirm = true
    } else if (player.editUpcoming(this.clearIds, 'remove')) this.close()
  }
}
