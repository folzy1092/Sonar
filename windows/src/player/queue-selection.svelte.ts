import { player } from './player.svelte'
import type { QueueChange } from './queue-edit'

/** Выбор принадлежит открытому представлению очереди. Между экранами его не переносим. */
export class QueueSelection {
  enabled = $state(false)
  private chosen = $state.raw(new Set<number>())
  private anchor: number | null = null
  entries = $derived(player.editableEntries)
  eligible = $derived(new Set(this.entries))
  selected = $derived(new Set([...this.chosen].filter(id => this.eligible.has(id))))
  target = $state.raw<{ target: number; after: boolean } | null>(null)
  confirm = $state(false)

  close = () => {
    this.chosen = new Set()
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

  all = () => {
    this.confirm = false
    this.anchor = null
    this.chosen = this.selected.size === this.entries.length ? new Set() : new Set(this.entries)
  }

  apply(action: QueueChange) {
    if (player.editUpcoming(this.selected, action)) this.close()
  }

  clear = () => {
    if (!this.confirm) {
      this.chosen = new Set(this.entries)
      this.confirm = true
    } else this.apply('remove')
  }
}
