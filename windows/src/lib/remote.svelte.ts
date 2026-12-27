// Пульт (Система → Пульт, remote/ в Rust): iPhone управляет этим Sonar по Wi-Fi.
// Включён `remote.enabled` — Rust поднимает сервер в локальной сети; команды телефона приходят событием
// `remote-command` и выполняются здесь тем же плеером, что и кнопки окна. Состояние плеера уходит в
// Rust (`remote_state`) при изменениях и раз в 5 с — оттуда всем подключённым телефонам.
import { untrack } from 'svelte'
import { api, errorText, onRemoteChanged, onRemoteCommand, onRemotePaired, onSyncApplied, type RemoteStatus, type Track } from './api'
import { isTauri } from './tauri'
import { settings } from './settings.svelte'
import { privateSession } from './private-session.svelte'
import { remotePairLimit } from './access'
import { mySubscription } from './my-subscription.svelte'
import { captureLibraryScope, onLibraryScopeChange } from './library-scope'
import { isRoomContext } from './rooms/room-context'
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
  private commandEpoch = 0
  private read = 0
  private policyRevision = $state(0)
  private pairPolicy: Promise<void> = Promise.resolve()

  init() {
    if (this.started || !isTauri) return
    this.started = true
    onLibraryScopeChange(changed => {
      // Команды нового владельца не должны ждать старый запрос карточек.
      this.chain = Promise.resolve()
      this.sent = null
      this.sentEntries = []
      if (changed) this.status = null
      if (this.timer) clearInterval(this.timer)
      this.timer = null
      this.policyRevision++
    })
    onRemoteCommand((raw) => {
      const cmd = parseCommand(raw)
      if (!cmd || player.privatePlayback) return
      if (this.commandEpoch !== player.remoteEpoch) {
        this.commandEpoch = player.remoteEpoch
        this.chain = Promise.resolve()
      }
      const entries = this.sentEntries
      const current = captureCommand()
      this.chain = this.chain
        .then(async () => { if (current()) await this.run(cmd, entries) })
        .catch(e => { if (current()) toast.show(errorText(e)) })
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
        void this.policyRevision
        const current = captureLibraryScope()
        const on = !this.buildBlocked && settings.get('remote.enabled')
        untrack(() => {
          this.enablePolicy = this.enablePolicy.then(async () => {
            if (current()) await this.apply(on && !this.buildBlocked)
          })
        })
      })
      // Смена прав может застать уже открытый код. Ограничение действует в нативном обработчике,
      // независимо от того, открыт ли экран настроек. Последняя политика не обгоняет предыдущую.
      $effect(() => {
        void this.policyRevision
        const current = captureLibraryScope()
        const limit = remotePairLimit(mySubscription())
        this.pairPolicy = this.pairPolicy.then(async () => {
          if (current()) await api.remoteSetPairLimit(limit)
        }).catch(() => {})
      })
      // изменилось что-то, кроме позиции, — шлём сразу
      $effect(() => {
        const s = this.snapshot()
        untrack(() => this.push(s))
      })
    })
  }

  private async apply(on: boolean) {
    const current = captureLibraryScope()
    try {
      await api.remoteSetEnabled(on)
    } catch (e) {
      if (current()) toast.show(errorText(e))
    }
    if (!current()) return
    this.sent = null
    this.sentEntries = []
    if (this.timer) clearInterval(this.timer)
    this.timer = on ? setInterval(() => this.push(this.snapshot()), TICK_MS) : null
    await this.refresh()
    if (current() && on) this.push(this.snapshot())
  }

  private async reloadSynced() {
    const current = captureLibraryScope()
    try {
      await library.load(true)
      if (!current()) return
      await library.refreshPlaylists(current)
      if (!current()) return
      await settings.reload()
    } catch (e) {
      if (current()) toast.show(errorText(e))
    }
    if (current()) await this.refresh()
  }

  async refresh() {
    const current = captureLibraryScope()
    const read = ++this.read
    const status = await api.remoteStatus().catch(() => null)
    if (current() && read === this.read) this.status = status
  }

  private snapshot(): RemoteState {
    if (player.privatePlayback) return buildState({
      current: null, positionMs: 0, durationMs: 0, playing: false, volume: 0, repeat: 'off',
      shuffle: false, liked: false, upNext: [], contextTitle: null,
    }, Date.now())
    const shared = isRoomContext(player.context)
    return buildState(
      {
        current: player.current,
        positionMs: player.positionMs,
        durationMs: player.durationMs,
        playing: player.playing,
        volume: player.volume,
        repeat: shared ? 'off' : player.repeat,
        shuffle: !shared && player.shuffle,
        liked: library.isLiked(player.current?.ref),
        upNext: shared || player.privateQueue ? [] : player.upNext,
        contextTitle: shared || player.privateQueue ? null : player.contextTitle,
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
    if (this.buildBlocked || player.privatePlayback) return
    // Команды транспорта передаёт roomCommandHook. Личная очередь и
    // перемешивание недоступны, пока проигрывателем владеет комната.
    if (isRoomContext(player.context) && (cmd.type === 'play' || cmd.type.startsWith('queue_'))) return
    const current = captureCommand()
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
        if (current() && !this.buildBlocked && target && likeNeedsToggle(library.isLiked(target.ref), cmd.value)) await library.toggleLike(target)
        return
      }
      case 'play': {
        if (cmd.wave) return void (await wave.startFromRemote(current))
        const track = await this.resolve(cmd.ref, cmd.track)
        if (!current() || this.buildBlocked) return
        if (!track) return toast.show(t('Пульт: трек не найден'))
        return void (await player.playList([track], 0, 'remote'))
      }
      case 'queue_add': {
        const track = await this.resolve(cmd.ref, cmd.track)
        if (!current() || this.buildBlocked) return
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

function captureCommand() {
  const account = captureLibraryScope()
  const privacy = privateSession.mark()
  const epoch = player.remoteEpoch
  return () => epoch === player.remoteEpoch && account() && privateSession.publicSince(privacy)
}

export const remote = new Remote()
