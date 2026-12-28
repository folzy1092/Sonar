// В WebKit пауза обоих деков сама по себе не выключает обработку эффектов.
// Оставляем время на хвост реверберации, перемотку и переход к следующей записи.
export class MacIdleAudio {
  private timer?: ReturnType<typeof setTimeout>
  private previews = 0
  private disposed = false
  private suspending = false

  constructor(private ctx: AudioContext, private active: () => boolean) {
    this.refresh()
  }

  private get busy() { return this.previews > 0 || this.active() }

  private wake() {
    if (this.ctx.state !== 'closed' && (this.suspending || this.ctx.state !== 'running'))
      void this.ctx.resume().catch(() => {})
  }

  refresh = () => {
    clearTimeout(this.timer)
    if (this.disposed) return
    if (this.busy) return this.wake()
    this.timer = setTimeout(() => void this.suspend(), 4000)
  }

  private async suspend() {
    if (this.disposed || this.busy || this.suspending || this.ctx.state !== 'running') return
    this.suspending = true
    try {
      await this.ctx.suspend()
    } catch { /* Устройство могло смениться или контекст уже закрыт. */ }
    finally {
      this.suspending = false
      // Воспроизведение могло начаться, пока WebKit выполнял suspend().
      if (!this.disposed && this.busy) this.wake()
    }
  }

  preview(signal: AbortSignal) {
    if (signal.aborted || this.disposed) return
    this.previews++
    this.refresh()
    signal.addEventListener('abort', () => {
      this.previews--
      this.refresh()
    }, { once: true })
  }

  dispose() {
    this.disposed = true
    clearTimeout(this.timer)
  }
}
