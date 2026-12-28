import { api, type Track } from '../../lib/api'
import { onImportScopeChange } from '../../lib/import-scope'
import { offline } from '../../lib/offline.svelte'
import { player } from '../player.svelte'
import { withAudioFile } from './file-use.svelte'
import { decodeLocal } from './analyze.svelte'
import { RATE, PreviewOutput, renderBassPair, renderPreview, type PreviewChoice } from './preview'

/** Одна активная проба на все экземпляры меню (основной и мини-плеер). */
let owner: ListeningSession | null = null
// decodeAudioData и startRendering нельзя оборвать. Новая пара ждёт завершения старого блока.
let rendering = Promise.resolve()

export class ListeningSession {
  index = $state(-1)
  loading = $state(false)
  failed = $state(false)
  private abort?: AbortController
  private output?: PreviewOutput
  private off?: () => void

  stop = () => {
    this.abort?.abort()
    this.off?.()
    this.output?.stop()
    this.output = undefined
    this.abort = undefined
    this.off = undefined
    this.loading = this.failed = false
    this.index = -1
    if (owner === this) owner = null
  }

  async select(index: number, choices: PreviewChoice[], replay?: {from:Track; to:Track; current:() => boolean}) {
    if (index === this.index) return this.stop()
    const next = replay ?? player.blend.next
    const bus = replay ? player.setPreviewBus : player.previewBus
    const epoch = player.remoteEpoch
    const order = player.order
    const pos = player.pos
    const entry = player.entryIds[order[pos]]
    const following = player.entryIds[order[pos + 1]]
    const current = () => epoch === player.remoteEpoch && (replay
      ? replay.current() && bus === player.setPreviewBus && player.canRepeatPair([replay.from,replay.to])
      : next === player.blend.next && bus === player.previewBus && player.blend.phase === 'planned' &&
        player.blend.next?.plan === choices[0]?.plan && player.pos === pos &&
        player.entryIds[player.order[pos]] === entry && player.entryIds[player.order[pos + 1]] === following)
    const media = player.media
    if (!bus || !media || !next || !current() ||
      !choices[index] || ![next.from, next.to].every(t => t.available &&
        t.duration_ms > 0 && t.duration_ms <= 600_000 && offline.allows(t))) return this.stop()
    if (owner !== this) owner?.stop()
    owner = this
    this.index = index
    if (this.loading) return
    const volume = media.volume
    if (this.output) {
      try { this.output.switchTo(index, volume) }
      catch { this.stop(); this.failed = true }
      return
    }
    this.failed = false
    this.loading = true
    this.abort = new AbortController()
    const signal = this.abort.signal
    this.off = onImportScopeChange(this.stop)
    for (const event of ['play', 'seeking', 'emptied', 'volumechange']) media.addEventListener(event, this.stop, { signal })
    window.addEventListener('pagehide', this.stop, { signal })
    const stale = () => {
      signal.throwIfAborted()
      if (current() && player.media === media) return false
      this.stop()
      return true
    }
    const previous = rendering
    let release!: () => void
    rendering = new Promise<void>(resolve => { release = resolve })
    try {
      await previous
      if (stale()) return
      const ctx = bus.context as AudioContext
      player.holdPreview(signal)
      if (ctx.state === 'suspended') {
        await Promise.race([ctx.resume(), new Promise<void>(resolve => signal.addEventListener('abort', () => resolve(), { once: true }))])
        if (stale()) return
      }
      const read = async (ref: string) => {
        signal.throwIfAborted()
        return withAudioFile(ref, async () => {
          const source = ref.startsWith('local:') ? await api.blendSource(ref) : await api.blendPreviewSource(ref)
          if (stale()) throw new Error('Пара сменилась')
          if (!source) throw new Error('Нет локальной записи')
          return decodeLocal(ref, source, signal, RATE)
        })
      }
      const a = await read(next.from.ref)
      if (stale()) return
      const b = next.from.ref === next.to.ref ? a : await read(next.to.ref)
      if (stale()) return
      const versions: AudioBuffer[] = []
      if (choices.length === 2 && choices[1].balanceBass && choices[1].plan === choices[0].plan) {
        versions.push(...await renderBassPair(choices[0], a, b))
        signal.throwIfAborted()
      } else {
        for (const choice of choices) {
          versions.push(await renderPreview(choice, a, b))
          if (stale()) return
        }
      }
      if (stale()) return
      this.output = new PreviewOutput(bus, versions, this.stop)
      this.loading = false
      this.output.switchTo(this.index, volume)
    } catch {
      if (signal.aborted) return
      this.stop()
      this.failed = true
    } finally {
      release()
    }
  }
}
