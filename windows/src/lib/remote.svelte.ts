// Пульт (Система → Пульт, remote/ в Rust): iPhone управляет этим Sonar по Wi-Fi.
// Включён `remote.enabled` — Rust поднимает сервер в локальной сети; команды телефона приходят событием
// `remote-command` и выполняются здесь тем же плеером, что и кнопки окна. Состояние плеера уходит в
// Rust (`remote_state`) при изменениях и раз в 5 с — оттуда всем подключённым телефонам.
import { untrack } from 'svelte'
import { api, errorText, onRemoteChanged, onRemoteCommand, onRemotePaired, onSyncApplied, type RemoteStatus, type Track } from './api'
import { isTauri } from './tauri'
import { settings } from './settings.svelte'
import { remotePairLimit } from './access'
import { mySubscription } from './my-subscription.svelte'
import { library } from './library.svelte'
import { toast } from './toast.svelte'
import { t } from './i18n.svelte'
import { player } from '../player/player.svelte'
import { wave } from '../player/my-wave.svelte'
import { applyQueueControl, buildState, likeNeedsToggle, parseCommand, queueIndexNow, shouldSend, type RemoteCommand, type RemoteState } from './remote-core'

/** Как часто сверяем позицию (шлём, только если перемотали или прошло 5 с). */
const TICK_MS = 1000

class Remote {
  private buildBlocked = $state(false)
  private enablePolicy: Promise<void> = Promise.resolve()

  setInstalledBuildBlocked(blocked: boolean) { this.buildBlocked = blocked }
  status = $state<RemoteStatus | null>(null)
  private started = false
  private sent: RemoteState | null = null
  // Локальные ID соответствуют индексам отправленного снимка. В сеть не передаются.
  private sentEntries: readonly number[] = []
  private timer: ReturnType<typeof setInterval> | null = null
  /** Команды по очереди: «играть» и следом 49 «в очередь» с телефона не должны обгонять друг друга. */
  private chain: Promise<void> = Promise.resolve()
  private pairPolicy: Promise<void> = Promise.resolve()

  init() {
    if (this.started || !isTauri) return
    this.started = true
    onRemoteCommand((raw) => {
      const cmd = parseCommand(raw)
      if (!cmd) return
      // Пока ждём предыдущую команду, ПК может отправить следующий снимок.
      const entries = this.sentEntries
      this.chain = this.chain
        .then(async () => {
          await this.run(cmd, entries)
        })
        .catch((e) => {
          toast.show(errorText(e))
        })
    })
    onRemoteChanged(() => void this.refresh())
    // телефон прислал лайки / плейлисты / настройки и ПК их применил — перечитать, что видно на экране
    onSyncApplied(() => void this.reloadSynced())
    onRemotePaired((name) => {
      toast.show(t('Пульт: {name} привязан', { name }))
      void this.refresh()
    })
    $effect.root(() => {
      $effect(() => {
        if (!settings.loaded) return
        const on = !this.buildBlocked && settings.get('remote.enabled')
        untrack(() => { this.enablePolicy = this.enablePolicy.then(() => this.apply(on && !this.buildBlocked)) })
      })
      // Смена прав может застать уже открытый код. Ограничение действует в нативном обработчике,
      // независимо от того, открыт ли экран настроек. Последняя политика не обгоняет предыдущую.
      $effect(() => {
        const limit = remotePairLimit(mySubscription())
        this.pairPolicy = this.pairPolicy.then(() => api.remoteSetPairLimit(limit)).catch(() => {})
      })
      // изменилось что-то, кроме позиции, — шлём сразу
      $effect(() => {
        const s = this.snapshot()
        untrack(() => this.push(s))
      })
    })
  }

  private async apply(on: boolean) {
    try {
      await api.remoteSetEnabled(on)
    } catch (e) {
      toast.show(errorText(e))
    }
    this.sent = null
    this.sentEntries = []
    if (this.timer) clearInterval(this.timer)
    this.timer = on ? setInterval(() => this.push(this.snapshot()), TICK_MS) : null
    await this.refresh()
    if (on) this.push(this.snapshot())
  }

  private async reloadSynced() {
    try {
      await library.load(true)
      await library.refreshPlaylists()
      await settings.reload()
    } catch (e) {
      toast.show(errorText(e))
    }
    await this.refresh()
  }

  async refresh() {
    try {
      this.status = await api.remoteStatus()
    } catch {
      this.status = null
    }
  }

  private snapshot(): RemoteState {
    return buildState(
      {
        current: player.current,
        positionMs: player.positionMs,
        durationMs: player.durationMs,
        playing: player.playing,
        volume: player.volume,
        repeat: player.repeat,
        shuffle: player.shuffle,
        liked: library.isLiked(player.current?.ref),
        upNext: player.upNext,
        contextTitle: player.contextTitle,
      },
      Date.now(),
    )
  }

  private push(next: RemoteState) {
    if (this.buildBlocked || !settings.get('remote.enabled') || !shouldSend(next, this.sent, next.position_at)) return
    this.sent = next
    this.sentEntries = next.queue.map((_, i) => player.entryIds[player.order[player.pos + 1 + i]])
    void api.remoteState(next).catch(() => {})
  }

  /** Трек по ref: из очереди, из присланного телефоном или из кэша метаданных. */
  private async resolve(ref: string, sent?: Track): Promise<Track | null> {
    const near = [player.current, ...player.upNext].find((x) => x?.ref === ref)
    if (near) return near
    if (sent) return sent
    const [cached] = await api.cachedTracks([ref])
    return cached ?? null
  }

  async run(cmd: RemoteCommand, entries = this.sentEntries) {
    if (this.buildBlocked) return
    switch (cmd.type) {
      case 'toggle':
        return void (await player.command('toggle'))
      case 'next':
        return void (await player.command('next'))
      case 'prev':
        return void (await player.command('prev'))
      case 'queue_cycle_repeat':
      case 'queue_toggle_shuffle':
        return applyQueueControl(cmd.type, player)
      case 'seek':
        return player.seek(cmd.ms)
      case 'volume':
        return player.setVolume(cmd.value)
      case 'like': {
        const target = cmd.ref ? await this.resolve(cmd.ref) : player.current
        if (!this.buildBlocked && target && likeNeedsToggle(library.isLiked(target.ref), cmd.value)) await library.toggleLike(target)
        return
      }
      case 'play': {
        if (cmd.wave) return void (await wave.start())
        const track = await this.resolve(cmd.ref, cmd.track)
        if (this.buildBlocked) return
        if (!track) return toast.show(t('Пульт: трек не найден'))
        return void (await player.playList([track], 0, 'remote'))
      }
      case 'queue_add': {
        const track = await this.resolve(cmd.ref, cmd.track)
        if (this.buildBlocked) return
        if (!track) return toast.show(t('Пульт: трек не найден'))
        return void (await player.addToQueue([track], cmd.next))
      }
      case 'queue_play_index': {
        if (!this.sent || !settings.get('remote.enabled')) return
        const now = player.order.slice(player.pos + 1).map(index => player.entryIds[index])
        const i = queueIndexNow(entries, cmd.index, now)
        if (i !== null) await player.jumpTo(i)
        return
      }
    }
  }
}

export const remote = new Remote()
