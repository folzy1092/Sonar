// This setting belongs to the installation. Keep one pending operation when
// the user leaves General and returns while the registry is still responding.
import { isMac } from '../../lib/desktop-platform'
import { api } from '../../lib/api'
import { settings } from '../../lib/settings.svelte'

export const autostart = new class {
  on = $state(false)
  phase = $state<'loading' | 'ready' | 'saving' | 'read-error' | 'write-error' | 'persist-error'>('loading')
  private reading = 0
  private retryTarget: boolean | undefined

  private async confirmed() {
    const confirmed = await api.autostartEnabled()
    if (typeof confirmed !== 'boolean') throw new Error('autostart status unavailable')
    return confirmed
  }

  async read() {
    if (this.phase === 'saving' || this.phase === 'persist-error') return
    const generation = ++this.reading
    this.phase = 'loading'
    try {
      const confirmed = await this.confirmed()
      if (generation === this.reading) {
        this.on = confirmed
        if (isMac && this.retryTarget === confirmed) {
          this.retryTarget = undefined
          this.phase = 'saving'
          return this.persist()
        }
        this.phase = this.retryTarget === undefined ? 'ready' : 'write-error'
      }
    } catch {
      if (generation === this.reading) this.phase = 'read-error'
    }
  }

  async change(next: boolean) {
    if (this.phase !== 'ready' && this.phase !== 'write-error' && this.phase !== 'persist-error') return
    this.phase = 'saving'
    this.retryTarget = undefined
    try {
      await api.setAutostart(next)
      this.on = next
    } catch {
      // A refused Windows operation may have already changed Run but not
      // StartupApproved. Re-read before exposing another editable toggle.
      this.retryTarget = next
      try {
        this.on = await this.confirmed()
        this.phase = 'write-error'
      } catch {
        this.phase = 'read-error'
      }
      return
    }
    await this.persist()
  }

  async retryWrite() {
    if (this.phase !== 'write-error' || this.retryTarget === undefined) return
    await this.change(this.retryTarget)
  }

  private async persist() {
    try {
      // Only a confirmed Windows state can become the preference reconciled on launch.
      await api.setSetting('system.autostart', this.on)
      settings.mirror('system.autostart', this.on)
      this.phase = 'ready'
    } catch {
      this.phase = 'persist-error'
    }
  }

  async retrySave() {
    if (this.phase !== 'persist-error') return
    this.phase = 'saving'
    try {
      // Windows settings may have changed since we last showed this error.
      this.on = await this.confirmed()
    } catch {
      this.phase = 'persist-error'
      return
    }
    await this.persist()
  }
}
