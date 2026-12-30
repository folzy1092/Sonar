// Движок плеера на <audio> (SPEC §9.2): поток с локального аудио-сервера Rust, HLS SoundCloud —
// через hls.js. Очередь, повтор, перемешивание, громкость, режим скорости, медиа-клавиши,
// запись player_state и plays в локальную базу (формат API.md §5).
// Два элемента для бесшовности и кроссфейда, GainNode нормализации — позже (W5).
import { action } from '../lib/actions'
import Hls from 'hls.js'
import { decodedHeader, playEl, recoverMse, releaseMse } from './mse/mse-stream'
import { mountStream } from './mount-stream'
import { untrack } from 'svelte'
import { removedTracks, isRemovedError } from '../lib/removed-tracks.svelte'
import { api, errorText, rawError, onMediaControl, onPlaylistEdited, onSyncApplied, type PlayerState, type Repeat, type StreamUrl, type Track, type TrackSound } from '../lib/api'
import { eq } from './eq.svelte'
import { Leveler } from './leveler'
import { applyOutputVolume, connectVolume, setCallGain } from './output-volume'
import { restDeck } from './blend/automation'
import { DeckChain } from './blend/deck-chain'
import { fallbackOverlapMs } from './blend/tail'
import type { BlendAnalysis } from './blend/analysis'
import { BlendController, type BlendVocalSnapshot, type NextPlan } from './blend/controller.svelte'
import { addLowCorrection } from './blend/low-mix'
import type { RoomDeckPair } from './blend/room-decks'
import { createBlendHost, type PlayerDeck } from './blend/player-host'
import { fixedTempoRate, makeFixedTempoTarget, pitchAtUserRate, type FixedTempoTarget } from './blend/fixed-tempo'
import { partyNext } from './blend/party-next'
import { isPartyContext } from './blend/party-core'
import { Effects } from './effects'
import { HeadphoneStage } from './headphones'
import { headphones } from './headphones.svelte'
import { pitchRatio, tempo } from './tempo.svelte'
import { GLIDE_MS, GLIDE_STEP_MS, glideRate, planSpeed, syncSpeedFlags } from './rate-glide'
import { withSpaceReverb } from './space'
import { OutputDevice } from './output-device.svelte'
import { MacIdleAudio } from './mac-idle'
import { MacFileClock } from './mac-file-clock'
import { MacOutput, nativeMacAudio } from './mac-output'
import { sleep } from './sleep.svelte'
import { albumRow } from './continue-context'
import { bindLegacySegment, ownList, playlistRows, PlaylistProjection, PlaylistRank, restoreOrigins, sourceOf, validOrigins, type QueueSlice, type SavedOrigin } from './playlist-queue'
import { myQuotasOn, mySubscription } from '../lib/my-subscription.svelte'
import { deepLocked, gatedReverb, gatedSpace } from '../lib/subscription'
import { settings } from '../lib/settings.svelte'
import { profileRestoreMode } from '../lib/settings-profile-v2-live'
import { isFallbackError, type ServiceId } from '../lib/services'
import { canReturn, FALLBACK_TOAST_MS, fallbackNotice, type Via } from '../lib/fallback'
import { t } from '../lib/i18n.svelte'
import { playableQueue } from '../lib/local'
import { offline } from '../lib/offline.svelte'
import { remoteFlags } from '../lib/remote-flags.svelte'
import { isLocalRef } from '../lib/services'
import { Clock } from '../lyrics/core/clock'
import { account } from '../lib/account.svelte'
import { privateSession } from '../lib/private-session.svelte'
import { accountChange, accountKeyOf, buildSnapshot, orderOf, pickSnapshot, restorableQueue, SnapshotWriter, SNAPSHOT_INTERVAL_MS, useLegacyRestore, type SnapshotBody } from './snapshot'
import { queueOwner, rememberQueue, recallQueue } from './queue-shelf'
import { orderWithPins } from './queue-pins'
import { plannedSlot, type Placement } from './queue-plan'
import { queueWallMs } from './queue-time'
import { editTail, undoTail, type EditRow, type QueueChange } from './queue-edit'
import { countsAsPlay, dropUpcoming, insertBatch, upcomingIndex, fallbackSkipPos, makeOrder, nextPos, nextRepeat, prevPos, queueExtra, restoreQueue, uniqueAutoIndices } from './queue'
import { toast } from '../lib/toast.svelte'
import { trackBackfill } from '../lib/track-backfill-run'
import { mergeMissing } from '../lib/track-backfill'
import { RECAP_CONTEXT } from '../lib/recap-music'
import { isRoomContext, repeatIn } from '../lib/rooms/room-context'
import { recentWindow } from './recent-window'
import { isCutShort, playbackDuration, rejectYandexPreview, streamExtent } from './truncated'
import { writeTrace } from './blend/trace'


type RestoreMode = 'none' | 'track' | 'queue'
/** Команды пользователя «извне» (медиаклавиши, пульт, мини-плеер): их может забрать режим клипа. */
export type PlayerCommand = 'play' | 'pause' | 'toggle' | 'next' | 'prev'
/** Что комнате сообщает только сам плеер: перемотка и две остановки, которые касаются лишь этого устройства. */
export type RoomOnlyCommand = 'seek' | 'output-lost' | 'pause-here'

/** Флаг: одноразовая миграция со старого `player_state` уже была (см. `useLegacyRestore`). */
const LEGACY_DONE_KEY = 'sonar.snapshot.legacyDone'
const legacyDone = (): boolean => {
  try {
    return localStorage.getItem(LEGACY_DONE_KEY) === '1'
  } catch {
    return false
  }
}
const markLegacyDone = () => {
  try {
    localStorage.setItem(LEGACY_DONE_KEY, '1')
  } catch {
    // нет хранилища — миграция просто повторится
  }
}

const HEARTBEAT_MS = 30_000
/** Затухание текущего трека, когда включили офлайн, а его нет на диске (с). */
const OFFLINE_FADE_SEC = 1.2
/** Кроссфейд-подстраховка, когда сведение не вышло, а свой кроссфейд выключен, мс (docs/BLEND.md §6.2). */
const BLEND_FALLBACK_MS = 6000
/** Сколько сыгранных помнить для короткой памяти последних треков (кольцу нужно 2 разных, повторы съедают места). */
const RECENT_HISTORY = 32

/** Снимок очереди плеера (`snapshotQueue` / `restoreQueue`). */
export interface QueueSnapshot {
  hiddenTrack?: boolean
  hiddenQueue?: boolean
  tracks: Track[]
  order: number[]
  pos: number
  entryIds: number[]
  positionMs: number
  context: string | null
  contextTitle: string | null
  autoIndices: Set<number>
  manualIndices: Set<number>
  pinnedIndices?: Set<number>
  autoRefs: Set<string>
}

function loadIntent(autoplay: boolean, startMs: number) {
  let finish!: () => void
  const done = new Promise<void>(resolve => { finish = resolve })
  return { autoplay, startMs, issued: false, done, finish }
}
type LoadIntent = ReturnType<typeof loadIntent>
type TrackEndHook = (t: Track, listenedMs: number, skipped: boolean, technical: boolean) => void
type Fade = { fromId?: number; el: HTMLAudioElement; hls: Hls | null; timer: ReturnType<typeof setTimeout> | null }

class Player {
  tracks = $state<Track[]>([])
  /** Порядок воспроизведения: индексы в `tracks` (перемешанный, если shuffle). */
  order = $state<number[]>([])
  pos = $state(0)
  /** Стабильные id элементов очереди, параллельно `tracks` (ключи строк очереди на странице плеера:
   *  при «вперёд / назад» строка переезжает, а не появляется заново — player/queue-view.ts). */
  entryIds = $state<number[]>([])
  private lastEntryId = 0
  // Права на вхождения читаем только из локальной библиотеки, только при действующем ограничении.
  private playlistRanks = $state.raw(new Map<string, PlaylistRank>())
  private projection = new PlaylistProjection()
  private playlistEpoch = 0
  // Команда пульта может ждать метаданные весь цикл «личное → комната → личное».
  // Не используем playlistEpoch: несколько явных команд к своей очереди идут по порядку.
  private roomEpoch = 0
  get remoteEpoch() { return this.roomEpoch }
  private playlistRequest = 0
  private playlistRevisions = new Map<string, number>()
  private accessPending: Promise<boolean> | null = null
  private heardEntry: number | null = null
  private finishingEntry = $state<number | null>(null)
  private offPlaylist: (() => void) | null = null
  private offPlaylistSync: (() => void) | null = null

  private permits(row: Track | null | undefined, limited?: boolean) {
    const source = sourceOf(row)
    return !row || !source || !(limited ?? myQuotasOn()) || !!this.playlistRanks.get(source.playlist)?.permits(source.item, source.original)
  }

  private queueSlice(): QueueSlice {
    return { tracks: this.tracks, entryIds: this.entryIds, pos: this.pos, order: this.order,
      autoIndices: this.autoIndices, manualIndices: this.manualIndices }
  }

  private async readRanks(rows: Track[]) {
    const epoch = this.playlistEpoch, session = account.sessionGeneration
    const ids = new Set(rows.map(row => sourceOf(row)?.playlist).filter((id): id is string => !!id))
    const requests = [...ids].map(id => ({ id, revision: this.playlistRevisions.get(id) }))
    const loaded = await Promise.all(requests.map(async ({ id }) => {
      try {
        const full = await api.playlist(id)
        return full.id === id ? full : null
      } catch { return null }
    }))
    if (epoch !== this.playlistEpoch || session !== account.sessionGeneration || !myQuotasOn() ||
        requests.some(({ id, revision }) => revision !== this.playlistRevisions.get(id))) return false
    const next = new Map(this.playlistRanks)
    requests.forEach(({ id }, i) => {
      const list = loaded[i]
      if (list) {
        bindLegacySegment(rows, list)
        next.set(id, new PlaylistRank(list))
      } else next.delete(id)
    })
    this.playlistRanks = next
    return true
  }

  private releaseSource() {
    this.leaveOffline(false)
    this.loadToken++
    this.playEpoch++
    this.forgetPendingLoad()
    this.blend.abort()
    this.endFade()
    this.stopLyricLoop()
    this.rateSource = null
    this.hls?.destroy()
    this.hls = null
    const deck = this.audio
    if (deck) {
      deck.pause()
      releaseMse(deck)
      deck.removeAttribute('src')
      deck.load()
    }
    this.heardEntry = null
    this.loading = false
    this.loadProgress = null
    this.playing = false
    this.playbackTimers(false)
  }

  /** B ещё без звука, A не успел затухнуть. Оставляем A на его реальной позиции, без нового play(). */
  private keepAudibleDeck() {
    const fade = this.fading
    if (!fade || fade.timer !== null || fade.fromId === undefined || fade.el.paused || fade.el.ended) return false
    const pos = this.order.indexOf(this.entryIds.indexOf(fade.fromId))
    if (pos < 0) return false
    this.fading = null
    this.releaseSource()
    this.audio = fade.el
    this.hls = fade.hls
    this.pos = pos
    this.heardEntry = fade.fromId
    this.rateSource = { el: fade.el, ref: this.current!.ref }
    this.durationMs = this.current!.duration_ms
    this.lastTick = fade.el.currentTime * 1000
    this.place(this.lastTick)
    this.freshDeck(fade.el, 1)
    this.setPlaying(true)
    return true
  }

  private projectPlaylist(continuous = false) {
    const before = this.entryIds[this.order[this.pos]]
    const denied = !this.permits(this.current)
    const finish = denied && continuous && before !== undefined
    const limited = myQuotasOn()
    const view = this.projection.apply(this.queueSlice(), row => !sourceOf(row) ||
      (this.permits(row, limited) && offline.allows(row)), finish)
    const changed = before !== view.entryIds[view.order[view.pos]]
    if (changed && before !== undefined) {
      this.finishPlay()
      this.releaseSource()
    }
    this.finishingEntry = finish ? before : null
    if (finish) this.stopLyricLoop()
    this.tracks = view.tracks
    this.entryIds = view.entryIds
    this.order = view.order
    this.pos = view.pos
    this.autoIndices = view.autoIndices
    this.manualIndices = view.manualIndices
    if (changed) {
      this.durationMs = this.current?.duration_ms ?? 0
      this.place(0)
      this.setPlaying(false)
    }
    return changed
  }

  private async refreshPlaylistAccess(edited?: string) {
    if (edited && !myQuotasOn()) return
    if (edited) this.playlistRevisions.set(edited, (this.playlistRevisions.get(edited) ?? 0) + 1)
    else this.playlistEpoch++
    const rows = this.projection.complete(this.queueSlice()).tracks
    const affected = (row: Track) => {
      const origin = sourceOf(row)
      return origin && (!edited || origin.playlist === edited)
    }
    if (!rows.some(affected)) return
    const epoch = edited ? ++this.playlistEpoch : this.playlistEpoch
    if (myQuotasOn() && this.current && affected(this.current) && this.crossing) this.keepAudibleDeck()
    const before = this.entryIds[this.order[this.pos]]
    const continuous = !!this.audio && !this.audio.paused && this.heardEntry === before
    if (myQuotasOn()) {
      const ranks = edited ? new Map(this.playlistRanks) : new Map<string, PlaylistRank>()
      if (edited) ranks.delete(edited)
      this.playlistRanks = ranks
      this.warmedFor = null
      this.blend.abort()
      if (!continuous && this.current && affected(this.current) && (this.pendingLoad || this.playing || this.fading)) {
        this.releaseSource()
        this.setPlaying(false)
      }
      const pending = this.readRanks(rows.filter(row => !ranks.has(sourceOf(row)?.playlist ?? '')))
      this.accessPending = pending
      try {
        if (!await pending) return
      } finally {
        if (this.accessPending === pending) this.accessPending = null
      }
    } else this.playlistRanks = new Map()
    if (this.playlistEpoch !== epoch) return
    this.projectPlaylist(continuous && !this.audio?.paused && before === this.entryIds[this.order[this.pos]])
    this.saveState()
  }


  context = $state<string | null>(null)
  /** Название контекста для очереди («Любимые», имя плейлиста, альбома, исполнителя). */
  contextTitle = $state<string | null>(null)

  playing = $state(false)
  /** Очередь доиграла до конца (стоит на последнем треке, пауза): «Слушать» начинает подборку заново
   *  (lib/listen.ts), а не продолжает последний трек. Снимается при загрузке трека и при игре. */
  ended = $state(false)
  loading = $state(false)
  /** Прогресс загрузки трека для анимации загрузки (components/LoadFx.svelte): `null` — не грузится,
   *  0…1 — этапы (ссылка на поток → метаданные / манифест → первый фрагмент → можно играть),
   *  −1 — сколько осталось, неизвестно (застряли посреди трека). */
  loadProgress = $state<number | null>(null)
  private loadDone: ReturnType<typeof setTimeout> | null = null

  /** Отметить этап загрузки: прогресс только растёт; 1 — готово, через 250 мс сброс. */
  private stage(p: number) {
    if (this.loadDone) clearTimeout(this.loadDone)
    this.loadDone = null
    if (p < 0) {
      this.loadProgress = -1
      return
    }
    const cur = this.loadProgress ?? 0
    this.loadProgress = p === 0 ? 0 : Math.max(cur < 0 ? 0 : cur, p)
    if (p >= 1) this.loadDone = setTimeout(() => (this.loadProgress = null), 250)
  }
  error = $state<string | null>(null)
  /** Сервис трека сам не играет (Spotify без Premium) — нужен резервный сервис, не сбой. */
  fallbackNeeded = $state(false)
  /** Трек играет не со своего сервиса (резервный сервис): откуда и почему; null — со своего. */
  via = $state<Via | null>(null)
  /** Откуда играет трек с выбранным «Играть из» (`stream_url`); null — «Авто», плашка как раньше. */
  source = $state<ServiceId | null>(null)
  positionMs = $state(0)
  durationMs = $state(0)
  /** Реальный формат потока для плашки: «AAC 160», «MP3 320», «FLAC». */
  quality = $state<string | null>(null)
  private streamInfo = $state.raw<Pick<StreamUrl, 'signal' | 'kind' | 'preview'> | null>(null)

  signalSnapshot() {
    const deck = this.speedDeck
    if (!deck || deck.error || this.error || !this.streamInfo || !this.quality || !this.current) return null
    const context = this.ctx && this.chains.has(deck) && this.ctx.state !== 'closed' ? this.ctx : null
    const sink = (this.macOutput ?? context ?? deck) as { sinkId?: unknown }
    return {
      ...this.streamInfo, quality: this.quality, ref: this.current.ref, via: this.via, source: this.source,
      header: decodedHeader(deck),
      graphRate: context?.sampleRate ?? null, systemDefault: sink.sinkId == null || sink.sinkId === '',
      rate: deck.playbackRate,
      effects: context ? {
        headphones: headphones.active, eq: eq.enabled && eq.gains.some(gain => Math.abs(gain) > 0.001),
        leveler: this.leveler?.enabled, pitch: this.chains.get(deck)?.usingPitch,
        reverb: this.effects?.usingReverb, space: this.effects?.usingSpace, blend: this.blend.started(),
      } : null,
    }
  }

  volume = $state(0.8)
  private beforeMute = 0.5
  toggleMute() {
    if (this.volume > 0) {
      this.beforeMute = this.volume
      if (nativeMacAudio && !settings.hasProfileOverride('player.volume')) {
        void api.setSetting('system.volume_before_mute', this.beforeMute).catch(() => {})
      }
      this.setVolume(0)
    } else this.setVolume(this.beforeMute)
  }
  repeat = $state<Repeat>('off')
  shuffle = $state(false)

  current = $derived<Track | null>(this.tracks[this.order[this.pos]] ?? null)
  /** Треки, которые дописал автоплей похожих (`autoplay.svelte.ts`), — в «Далее» они идут
   *  отдельным блоком под тумблером, свои «В очередь» встают перед ними. Новая очередь — пусто. */
  autoIndices = $state(new Set<number>())
  manualIndices = $state(new Set<number>())
  pinnedIds = $state.raw(new Set<number>())
  readonly pinRanks = $derived.by(() => {
    const ranks = new Map<number, number>()
    if (this.pinnedIds.size) for (let p = this.pos + 1; p < this.order.length; p++) {
      const id = this.entryIds[this.order[p]]
      if (this.pinnedIds.has(id)) ranks.set(id, ranks.size + 1)
    }
    return ranks
  })

  private pinIndices(queue: QueueSlice) {
    const indices = new Set<number>()
    if (this.pinnedIds.size) for (let p = queue.pos + 1; p < queue.order.length; p++) {
      const i = queue.order[p]
      if (this.pinnedIds.has(queue.entryIds[i])) indices.add(i)
    }
    return indices
  }

  pinUpcoming(selection: ReadonlySet<number>, on: boolean) {
    if (!selection.size || isRoomContext(this.context) || isPartyContext(this.context)) return false
    const entries = new Set(this.editableEntries)
    if ([...selection].some(id => !entries.has(id))) return false
    const pins = new Set(this.pinnedIds)
    for (const id of selection) {
      if (on) pins.add(id)
      else pins.delete(id)
    }
    this.touch()
    this.pinnedIds = pins
    if (on) {
      const tail = this.order.slice(this.firstEditable)
      const pinned = (i: number) => pins.has(this.entryIds[i])
      this.order = [...this.order.slice(0, this.firstEditable), ...tail.filter(pinned), ...tail.filter(i => !pinned(i))]
    }
    this.saveState()
    return true
  }
  /** Обратная совместимость и подбор похожих. Не исключать ручные повторы из числа исходных треков. */
  autoRefs = $derived.by(() => {
    const refs = new Set<string>()
    for (const i of this.autoIndices) if (this.tracks[i]) refs.add(this.tracks[i].ref)
    if (refs.size) this.tracks.forEach((t, i) => { if (!this.autoIndices.has(i)) refs.delete(t.ref) })
    return refs
  })
  /** Сейчас играет трек автоплея, а не твоей очереди — плейлист доиграл. */
  inAuto = $derived(!!this.current && this.autoIndices.has(this.order[this.pos]))

  /** «Далее» — треки после текущего в порядке воспроизведения. */
  upNext = $derived(this.order.slice(this.pos + 1).map((i) => this.tracks[i]))
  /** Сведение включено: тумблером `audio.blend` или само в сете (контекст `party:`) — и не отключено дистанционно
   *  (`remote-flags.svelte.ts`). Флаг только гасит функцию: настройка не меняется, идущий переход контроллер доводит сам
   *  (`consider` для начатого перехода не смотрит на `enabled`), музыка не останавливается. */
  get blendOn(): boolean {
    // Sonar Deep (docs/DEEP.md): без подписки при включённых пределах и в режиме тестирования Free тумблер и сет не сводят
    const asked = (settings.get('audio.blend') || isPartyContext(this.context)) && !deepLocked(mySubscription())
    return asked && !remoteFlags.off('blend')
  }

  /** Активный «дек» — тот, что сейчас звучит и управляется. Реактивный: тексту песни нужно знать,
   *  что после кроссфейда играет другой <audio>. */
  private audio = $state.raw<HTMLAudioElement | null>(null)
  private rateSource = $state.raw<{ el: HTMLAudioElement; ref: string } | null>(null)
  /** Два дека для кроссфейда и бесшовного: следующий трек стартует на втором, пока первый затухает. */
  private decks: HTMLAudioElement[] = []
  /** Цепочка звука каждого дека в Web Audio: громкость (кроссфейд меняет их местами), изолятор,
   *  фильтр, эхо и тон трека этого дека (docs/BLEND.md §3). */
  private chains = new Map<HTMLAudioElement, DeckChain>()
  /** Старый дек принадлежит переходу уже во время загрузки следующего; таймер появляется после старта. */
  private fading: Fade | null = null
  private get crossing() { return this.fading !== null && this.fading.timer === null }
  private pendingLoad: LoadIntent | null = null
  private playEpoch = 0 // пауза или новый play лишают старый промис права менять плеер
  private forgetPendingLoad() {
    this.pendingLoad?.finish()
    this.pendingLoad = null
  }
  /** Для какого следующего трека уже заранее запрошен поток. */
  private warmedFor: string | null = null
  private hls: Hls | null = null
  private installedBuildBlocked = false
  private loadToken = 0
  /** Загрузка, для которой обрезку потока уже лечили (тот же трек из резерва с места обрыва): второй раз — дальше. */
  private truncatedTried = -1
  private deniedYandexToken = -1
  private explicitPreview = false
  private listenedMs = 0
  private startedAt = 0
  private playPrivacy = $state<number | null>(privateSession.mark())
  private privacyEntry: number | undefined
  // После выхода новый трек публичен, соседи из приватной очереди остаются на устройстве.
  private hiddenQueue = $state(false)
  get privateQueue() { return this.hiddenQueue || this.privatePlayback }

  get privatePlayback() {
    return privateSession.active || (!!this.current && !privateSession.publicSince(this.playPrivacy))
  }

  private bindPrivacy(mark: number | null) {
    const entry = this.entryIds[this.order[this.pos]]
    if (entry == null || this.privacyEntry !== entry || !privateSession.publicSince(mark)) this.playPrivacy = mark
    this.privacyEntry = entry
  }

  /** Главная продолжает тот же слот деки без повторной сборки очереди. */
  get canContinueAtHome() {
    if (this.playing || this.loading || this.ended || this.error || this.installedBuildBlocked ||
        this.sharedSessionProtected || this.privateQueue || !this.current ||
        !this.current.available || !this.permits(this.current) || !offline.allows(this.current) ||
        removedTracks.refs.has(this.current.ref) || !this.context || !/^(album:|playlist:pl_)/.test(this.context)) return false
    const index = this.order[this.pos]
    return !!this.entryIds[index] && !this.manualIndices.has(index) && !this.autoIndices.has(index) &&
      this.positionMs > 0 && (!this.durationMs || this.positionMs < this.durationMs)
  }
  private lastTick = 0
  private heartbeat: ReturnType<typeof setInterval> | null = null
  /** Снимок очереди для восстановления после аварии (`snapshot.ts`): запись по таймеру, на смене состояния и в фон. */
  private snapTimer: ReturnType<typeof setInterval> | null = null
  /** Аккаунт, которому принадлежит очередь в памяти (id или 'local'); null — ещё не известен. */
  private snapAccount: string | null = null
  private snapScope: string | undefined
  private sameSession(account: string, scope: string | undefined): boolean {
    return account === this.snapAccount && scope === this.snapScope && scope === settings.verifiedProfileStamp()
  }
  private keyWaiters: Array<(key: string) => void> = []
  /** Очередь только что поднята из снимка и пользователь её ещё не трогал: серверу состояние не шлём (`saveState`) —
   *  иначе восстановленное старое состояние перезатрёт то, что успело записать другое устройство. Локальный снимок пишем. */
  private restoredUntouched = false
  private readonly snap = new SnapshotWriter({
    save: async (acc, seq, body) => {
      const scope = this.snapScope
      if (!scope || !this.sameSession(acc, scope)) return false
      const ok = await api.playerSnapshotSave(acc, seq, body, scope)
      if (ok && this.sameSession(acc, scope)) markLegacyDone() // снимки пошли — старый путь больше не нужен
      return ok
    },
    account: () => this.snapAccount,
    build: (acc, seq) => this.snapshotBody(acc, seq),
    warn: (message, error) => console.warn(message, error),
  })
  /** Часы таймлайна (PlaybackClock): между редкими timeupdate позиция идёт от якоря
   *  по performance.now() с учётом скорости, полосы прогресса рисуются каждый кадр. */
  private clock = new Clock()
  private frameSubs = new Set<(ms: number) => void>()
  private raf = 0
  private stopSettings?: () => void
  private offMedia: (() => void) | null = null
  private offOffline: (() => void) | null = null
  private offBackfill: (() => void) | null = null
  private ctx: AudioContext | null = null
  private mix: GainNode | null = null
  private macOutput?: MacOutput
  private idleAudio?: MacIdleAudio
  private readonly fileClock = nativeMacAudio ? new MacFileClock() : null

  holdPreview(signal: AbortSignal) { this.idleAudio?.preview(signal) }

  private afterWake?: () => void

  get testDestination() { return this.macOutput?.input ?? this.ctx?.destination }

  // Во сне не теряем позицию. Команда пользователя, смена выхода или аккаунта,
  // истёкший таймер и запрет воспроизведения отменяют только отложенный запуск.
  private async powerChanged(kind: 'sleep' | 'wake' | 'devices') {
    if (kind === 'devices') return
    if (kind === 'sleep') {
      this.snap.schedule()
      // При скрытии окна WebKit может отложить события play и pause до пробуждения.
      // Свойство paused на самом элементе меняется сразу, флаг интерфейса отстаёт.
      if (!this.audio || this.audio.paused || this.sharedSessionProtected) return
      const deck = this.audio, token = this.loadToken, owner = account.sessionGeneration
      const revision = this.output.revision, intent = this.intentGeneration
      this.pause()
      const generation = this.pauseGeneration
      this.afterWake = () => {
        if (this.audio !== deck || this.loadToken !== token || account.sessionGeneration !== owner ||
            this.output.revision !== revision || this.intentGeneration !== intent || this.pauseGeneration !== generation ||
            !deck.paused || this.inCall || this.sharedSessionProtected || this.output.issue === 'lost' ||
            (sleep.endsAt !== null && Date.now() >= sleep.endsAt)) return
        void this.play(false)
      }
    } else {
      const pending = this.afterWake
      this.afterWake = undefined
      await this.output.refresh()
      if (this.audio && !this.audio.paused) this.resumeContext()
      else pending?.()
    }
  }

  private resumeContext() {
    const ctx = this.ctx
    // После переключения Bluetooth WebKit может сообщить также interrupted.
    if (ctx && ctx.state !== 'running' && ctx.state !== 'closed') void ctx.resume().catch(() => {})
  }
  private masterVolume: GainNode | null = null
  private callVolume: GainNode | null = null

  private get bookmarkOwner() {
    return settings.verifiedProfileStamp() && !this.privateQueue && !isRoomContext(this.context)
      ? queueOwner(account.server, this.accountKey()) : null
  }

  get previewBus() {
    if (!this.ctx || !this.audio?.paused || this.audio.muted || this.playing || this.loading || this.sharedSessionProtected) return null
    return this.mix
  }

  /** Нормализация громкости (`audio.normalize`). */
  leveler: Leveler | null = null
  private effects: Effects | null = null
  /** Кто слушает конец трека (своя волна): трек, сколько прослушано, пропущен ли вручную. */
  private endHooks = new Set<TrackEndHook>()
  private durationHooks = new Set<(ms: number) => void>()
  /** Очередь доиграла до конца: вернуть true, если кто-то продолжил (похожие после очереди). */
  onQueueEnd: ((last: Track) => boolean) | null = null
  /** Спектр звука для волны на странице плеера (Web Audio). */
  analyser: AnalyserNode | null = null

  /** Готовый анализ трека для сведения — подставляет `blend/analyze.svelte.ts` (без него — кроссфейд). */
  blendAnalysisOf: (ref: string) => BlendAnalysis | null = () => null
  blendVocalsOf: (ref: string) => BlendVocalSnapshot | undefined = () => undefined
  private fixedTempo = $state.raw<{ scope: string; target?: FixedTempoTarget } | null>(null)

  get fixedTempoActive(): boolean { return this.fixedTempo?.scope === this.context }

  get fixedTempoPlaying(): number | null {
    return this.fixedTempoActive ? this.fixedTempo?.target?.bpm ?? null : null
  }

  endFixedTempo(): void {
    this.fixedTempo = null
  }

  /** Идёт смена трека с наложением: кроссфейд старого дека или звучащий переход сведения (клипы не входят посреди). */
  get transitioning(): boolean {
    return this.fading !== null || this.blend.phase === 'prerolling' || this.blend.started()
  }

  /** Область будущего плана для кнопок сведения; повтор одинакового ref — другое вхождение. */
  get blendPlanScope(): string | null {
    if (!this.blendOn || !this.audio || !this.ctx || !this.current || !this.playing || this.loading || this.transitioning ||
        this.error || this.installedBuildBlocked || this.repeatMode === 'one' || this.lyricLoop || this.inCall ||
        this.finishingEntry !== null || this.offlineFade !== null || this.context === RECAP_CONTEXT ||
        this.mediaPlayingHook?.() != null || this.provisionalRef || sleep.waitsFor(this.current.ref) ||
        this.fixedTempoActive || isRoomContext(this.context) || !this.permits(this.current) || !offline.allows(this.current)) return null
    const duration = this.deckDuration(this.audio)
    if (streamExtent(this.current.duration_ms, duration, this.explicitPreview) !== 'full') return null
    const p = nextPos(this.pos, this.order.length, this.repeatMode, false)
    const b = p === null ? null : this.tracks[this.order[p]]
    const aId = this.entryIds[this.order[this.pos]], bId = p === null ? undefined : this.entryIds[this.order[p]]
    if (!b || !Number.isInteger(aId) || !Number.isInteger(bId) || aId === bId ||
        !this.permits(b) || !offline.allows(b) || b.available === false) return null
    return JSON.stringify([account.sessionGeneration, this.loadToken, this.context, aId, bId,
      this.current.ref, b.ref, tempo.rate, tempo.linked, settings.get('audio.blend_type')])
  }

  anotherBlendMoment(expected: NextPlan<Track>, scope: string): boolean {
    return this.blendPlanScope === scope && this.blend.another(expected, scope)
  }

  seekBlendPreview(expected: NextPlan<Track>, scope: string): void {
    if (this.blendPlanScope !== scope) return
    const ms = this.blend.previewAtMs(expected, scope)
    if (ms !== null) this.seek(ms, true, { expected, scope })
  }

  /** Идёт переход сведения: скоростью и тоном дек управляет контроллер, не меню скорости. */
  private blendHeld = false
  private readonly blendHost = createBlendHost({
    ctx: () => this.ctx,
    startDelay: (el) => this.fileClock?.delay(el) ?? 0,
    otherDeck: () => this.decks.find((d) => d !== this.audio) ?? null,
    chain: (el) => this.chains.get(el),
    analysis: (ref) => this.blendAnalysisOf(ref),
    vocals: (ref) => this.blendVocalsOf(ref),
    promote: (el, hls, s, track, listenedMs, savedSound, privacy) => this.adoptDeck(el, hls, s, track, listenedMs, savedSound, privacy),
    targetRate: (el) => this.audio === el ? this.speedPlan.rate : undefined,
    hold: (on) => {
      this.blendHeld = on
      this.leveler?.hold(on)
      if (on) this.endGlide(true)
      // Контроллер вернул B к своей скорости внутри сведения; здесь нет нового выезда.
      else this.applySpeed()
    },
    deckError: (el) => {
      if (!this.blend.onDeckError(el) && el === this.audio) void this.onMediaError('HLS')
    },
    mount: (el, stream, atSec) => mountStream(el, stream, atSec, settings.get('audio.mse')),
    deckState: (el) => this.deckState(el),
    via: (el) => (el === this.audio ? (this.via?.service ?? null) : null),
    disabledRemotely: () => remoteFlags.off('blend'),
  })
  /** Почему дек сейчас не звучит, хотя не на паузе (`waiting` / `stalled`) — для журнала переходов. */
  private waitReason = new WeakMap<HTMLAudioElement, string>()

  private deckState(el: HTMLAudioElement): string {
    const why = this.waitReason.get(el)
    if (why) return `waiting(${why})`
    return el.readyState < HTMLMediaElement.HAVE_FUTURE_DATA ? 'buffering' : 'playing'
  }

  /** Сведение (DJ-переходы, docs/BLEND.md): ведёт переход вместо кроссфейда, когда есть анализ обоих треков. */
  readonly blend = new BlendController<Track, PlayerDeck>(this.blendHost)

  private releaseRoomMix: (() => void) | null = null

  /** Только для подтверждённой очереди комнаты. Источник B запрашивает этот клиент. */
  async loadRoomPair(context: string, aRef: string, track: Track, cueMs: number): Promise<RoomDeckPair | null> {
    const el = this.audio, chain = el && this.chains.get(el)
    if (!el || !chain || this.context !== context || !isRoomContext(context) || this.current?.ref !== aRef ||
        this.installedBuildBlocked || this.error || this.via || this.explicitPreview || !this.streamInfo || this.streamInfo.preview ||
        (this.streamInfo.kind === 'hls' && !this.hls) ||
        !track.available || !offline.allows(track) || !this.permits(track) || remoteFlags.off('blend')) return null
    this.releaseRoomMix?.()
    const token = this.loadToken, owner = account.sessionGeneration
    const current = () => token === this.loadToken && owner === account.sessionGeneration &&
      this.context === context && this.audio === el && this.current?.ref === aRef
    const b = await this.blendHost.load(track, cueMs / 1000)
    if (!b) return null
    if (!current() || !b.fullSource || !offline.allows(track) || !this.permits(track)) {
      this.blendHost.release(b)
      return null
    }
    const a = { el, chain }
    const release = () => {
      if (this.releaseRoomMix !== release) return
      this.releaseRoomMix = null
      this.blendHost.release(b)
      if (current()) this.freshDeck(el, 1)
    }
    this.releaseRoomMix = release
    const valid = () => current() && this.releaseRoomMix === release && !this.installedBuildBlocked &&
      offline.allows(track) && !this.error && !this.via && !b.el.error && !remoteFlags.off('blend')
    return {
      a, b, valid, release,
      firstPlay: () => this.blendHost.firstPlay?.(b),
      promote: listened => {
        if (!valid() || !this.current || b.el.paused) return false
        const previous = this.current, id = this.entryIds[this.order[this.pos]]
        this.tracks = [previous, track]
        this.order = [0, 1]
        this.pos = 0
        this.entryIds = [id, ...this.freshIds(1)]
        this.blendHost.promote(b, listened, { rate: 1, pitch: 0, linked: false })
        if (this.audio !== b.el) {
          this.tracks = [previous]
          this.order = [0]
          this.entryIds = [id]
          return false
        }
        this.releaseRoomMix = null
        this.blendHost.release(a)
        this.tracks = [track]
        this.order = [0]
        this.entryIds = [this.entryIds[1]]
        this.pos = 0
        tempo.enterRoom()
        this.applySpeed()
        return true
      },
    }
  }

  /** Движок подстраивается к общей скорости. В меню при этом остаётся значение с сервера. */
  private roomRate = $state<number | null>(null)
  private roomBaseRate = $state<number | null>(null)

  get roomSpeedLabel(): number | null {
    return isRoomContext(this.context) ? this.roomBaseRate ?? 1 : null
  }

  setRoomRate(rate: number | null, base = rate) {
    this.roomBaseRate = base
    if (this.roomRate === rate) return
    this.roomRate = rate
    this.applySpeed()
  }

  /** Повтор с учётом комнаты: там очередь общая, и «повтор» её не зацикливает. */
  private get repeatMode(): Repeat {
    if (this.finishingEntry !== null) return 'off'
    return repeatIn(this.context, this.repeat)
  }

  get queueUnbounded() {
    return this.context === 'wave' || this.context === 'artist-walk' || !!this.lyricLoop || this.repeatMode !== 'off'
  }

  private get overlapMs() {
    const cf = Math.max(0, Number(settings.get('audio.crossfade')) || 0)
    return cf > 0 ? cf * 1000 : this.blendOn ? BLEND_FALLBACK_MS : settings.get('audio.gapless') ? 250 : 0
  }

  // Позиция текущей песни меняется чаще порядка. Суммируем только при изменении входных данных.
  queueWallTime = $derived.by(() => {
    if (!this.current || this.queueUnbounded) return null
    const pair = this.blend.current ?? this.blend.next
    const plan = this.blendOn && pair && pair.from.ref === this.current.ref && pair.to.ref === this.upNext[0]?.ref
      ? pair.plan : undefined
    return queueWallMs([this.durationMs || this.current.duration_ms, ...this.upNext.map(t => t.duration_ms)],
      this.speedTarget, this.overlapMs, plan)
  })

  get nextTrackPreview(): Track | null {
    if (!this.current || this.lyricLoop || this.repeatMode === 'one') return null
    const p = nextPos(this.pos, this.order.length, this.repeatMode, false)
    const row = p == null || p === this.pos ? null : this.tracks[this.order[p]]
    return row && this.permits(row) ? row : null
  }

  get nextDownloadRef(): string | null {
    return this.nextTrackPreview?.ref ?? null
  }

  /** Сам <audio> — тексту нужны его события для своих часов (lyrics/LyricsView). */
  get media(): HTMLAudioElement | null {
    return this.audio
  }

  /** A reused audio element keeps its old playbackRate even while the next source is missing. */
  get speedDeck(): HTMLAudioElement | null {
    const source = this.rateSource
    return source && source.el === this.audio && source.ref === this.current?.ref ? source.el : null
  }

  private get speedPlan() {
    const room = isRoomContext(this.context) ? this.roomRate : null
    return { room, rate: room ?? tempo.rate }
  }

  get speedTarget(): number {
    return this.speedPlan.rate
  }

  private startupProfile: Promise<boolean> | undefined
  private initialQueue: Promise<void> | null = null

  /** На холодном запуске комната не должна опередить личный снимок или выбор «Ничего». */
  get pendingQueueRestore() { return this.initialQueue }

  init(profileReady?: Promise<boolean>) {
    if (this.audio) return
    this.startupProfile = profileReady
    const make = () => {
      const el = new Audio()
      el.preload = 'auto'
      // поток идёт с 127.0.0.1 с CORS — без этого Web Audio получит тишину
      el.crossOrigin = 'anonymous'
      this.listen(el)
      return el
    }
    this.decks = [make(), make()]
    this.audio = this.decks[0]
    this.connectAnalyser()
    this.applyVolume()
    this.applySpeed()
    this.initRest()
  }

  private deckDuration(a: HTMLAudioElement, track = this.current) {
    const local = nativeMacAudio && track && isLocalRef(track.ref)
    return playbackDuration(a.duration * 1000, local ? track.duration_ms : undefined)
  }

  /** A native file duration is meaningful only after metadata. The MSE timeline can
   * be a growing buffer or a stale Xing/FLAC size declaration, not measured audio.
   * Do not turn either into a playback denial; real EOF is handled separately. */
  private measuredPreviewDuration(a: HTMLAudioElement): number {
    if (a.src?.startsWith('blob:')) return 0
    return a.readyState >= 1 ? this.deckDuration(a) : 0
  }

  /** Reject once, keeping the logical queue entry available for manual Next/retry. */
  private blockYandexPreview(a: HTMLAudioElement): boolean {
    if (this.deniedYandexToken === this.loadToken) return true
    const track = this.current
    const stream = this.streamInfo
    if (!track || !stream || a !== this.audio || this.speedDeck !== a) return false
    const measured = this.measuredPreviewDuration(a)
    if (!rejectYandexPreview(track.ref, { ...stream, via: this.via, source: this.source }, track.duration_ms, measured)) return false
    this.deniedYandexToken = this.loadToken
    const service = stream.signal?.service ?? this.via?.service ?? track.ref.split(':')[0]
    writeTrace(`YandexPreview REJECTED ref=${track.ref} source=${service} preview=${Number(!!stream.preview)} expected_ms=${track.duration_ms} measured_ms=${Math.round(measured)}`)
    ++this.playEpoch
    this.stopLyricLoop()
    this.blend.abort()
    this.rateSource = null
    a.pause()
    this.hls?.destroy()
    this.hls = null
    releaseMse(a)
    a.removeAttribute('src')
    a.load()
    this.onError(t('Только отрывок'))
    return true
  }

  private updateDuration(a: HTMLAudioElement) {
    // Пока ждём новый поток, длительность прежнего не должна ограничивать перемотку.
    if (this.speedDeck !== a || this.blockYandexPreview(a)) return
    const duration = this.deckDuration(a)
    if (duration) this.durationMs = duration
    // Длительность может уточниться уже после подготовки B.
    if (streamExtent(this.current?.duration_ms ?? 0, duration, this.explicitPreview) !== 'full') {
      this.blend.abort()
    }
  }

  /** События дека — только от активного: затухающий после кроссфейда не трогает плеер. */
  private listen(a: HTMLAudioElement) {
    const own =
      <E extends Event>(fn: (e: E) => void) =>
      (e: E) => {
        if (a === this.audio) fn(e)
      }
    const addEventListener = (type: string, fn: (e: Event) => void) => a.addEventListener(type, own(fn))
    // состояние дека для журнала переходов — у обоих деков, не только у активного
    a.addEventListener('waiting', () => this.waitReason.set(a, 'waiting'))
    a.addEventListener('stalled', () => this.waitReason.set(a, 'stalled'))
    a.addEventListener('play', () => { if (this.installedBuildBlocked) a.pause() })
    if (nativeMacAudio) {
      this.fileClock?.observe(a, () => this.ctx?.state === 'running' ? this.ctx.currentTime : undefined)
      for (const event of ['play', 'pause', 'ended', 'emptied'])
        a.addEventListener(event, () => this.idleAudio?.refresh())
    }
    for (const type of ['playing', 'pause', 'emptied']) a.addEventListener(type, () => this.waitReason.delete(a))

    addEventListener('play', () => { if (!this.blockYandexPreview(a)) this.setPlaying(true) })
    addEventListener('pause', () => this.setPlaying(false))
    addEventListener('waiting', () => {
      this.loading = true
      // буфер кончился посреди трека — сколько ждать, неизвестно
      if (this.loadProgress === null) this.stage(-1)
    })
    addEventListener('playing', () => {
      if (this.blockYandexPreview(a)) return
      if (this.speedDeck === a && !a.paused) this.heardEntry = this.entryIds[this.order[this.pos]] ?? null
      this.loading = false
      if (this.loadProgress !== null) this.stage(1)
    })
    addEventListener('canplay', () => {
      this.loading = false
      if (this.loadProgress !== null) this.stage(1)
    })
    addEventListener('loadedmetadata', () => {
      if (this.blockYandexPreview(a)) return
      if (this.loadProgress !== null && this.loadProgress >= 0) this.stage(0.7)
    })
    addEventListener('durationchange', () => this.updateDuration(a))
    // The logical queue entry changes before the reused native element is mounted to its new source.
    // An event from A must not latch A's position into B's monotonic clock, even for equal refs.
    // HLS may already be attached while currentTime is still 0 before metadata; preserve place().
    const ownsTimeline = () => this.speedDeck === a && a.readyState !== HTMLMediaElement.HAVE_NOTHING
    addEventListener('timeupdate', () => { if (ownsTimeline()) this.onTime() })
    const tick = (fn: () => void) => () => {
      if (!ownsTimeline()) return
      fn()
      this.syncFrames()
    }
    const now = () => performance.now()
    addEventListener('timeupdate', tick(() => this.clock.sample(a.currentTime, now())))
    addEventListener('playing', tick(() => this.clock.play(a.currentTime, now(), a.playbackRate)))
    addEventListener('pause', tick(() => this.clock.hold(a.currentTime)))
    addEventListener('waiting', tick(() => this.clock.hold(a.currentTime)))
    addEventListener('seeking', tick(() => this.clock.seek(a.currentTime)))
    addEventListener(
      'seeked',
      tick(() => (a.paused ? this.clock.hold(a.currentTime) : this.clock.play(a.currentTime, now(), a.playbackRate))),
    )
    addEventListener('ratechange', tick(() => this.clock.setRate(a.playbackRate, a.currentTime, now())))
    // плашка OBS досчитывает позицию сама — сверяем её, когда звук пошёл, встал, перемотан или сменил скорость
    const obs = (playing: () => boolean) =>
      tick(() => void api.obsClock(Math.round(a.currentTime * 1000), playing(), a.playbackRate).catch(() => {}))
    addEventListener('playing', obs(() => true))
    addEventListener('waiting', obs(() => false))
    addEventListener('seeked', obs(() => !a.paused))
    addEventListener('ratechange', obs(() => !a.paused && a.readyState >= HTMLMediaElement.HAVE_FUTURE_DATA))
    addEventListener('ended', () => this.onEnded())
    // мимо own(): ошибку второго дека разбирает сведение (пока B грузится — сама загрузка в player-host)
    a.addEventListener('error', () => {
      // MSE не справилось (кодек, кривой кадр) — тот же файл прямой ссылкой с той же секунды, без ошибки
      if (recoverMse(a)) return
      // error без a.error (элемент уже сброшен, событие не про воспроизведение) — не сбой
      if (!a.error) return
      if (a === this.audio) void this.onMediaError(a.error?.message || t('не удалось воспроизвести'))
      else this.blend.onDeckError(a)
    })
  }

  /** Одна точка входа для SMTC, трея и горячих клавиш. Старое событие не должно двигать скрытую деку. */
  mediaControl(action: string) {
    switch (action) {
      case 'stop': return this.command('pause')
      case 'previous': return this.command('prev')
      case 'play': case 'pause': case 'next': case 'prev': case 'toggle': return this.command(action)
    }
    if (!/^seek:[0-9]+$/.test(action) || this.installedBuildBlocked || this.mediaPlayingHook?.() != null) return
    const ms = Number(action.slice(5))
    if (Number.isSafeInteger(ms)) this.seek(ms)
  }

  private initRest() {
    this.offMedia = onMediaControl(action => { void this.mediaControl(action) })

    this.offPlaylist = onPlaylistEdited(id => { void this.refreshPlaylistAccess(id) })
    this.offPlaylistSync = onSyncApplied(() => { if (myQuotasOn()) void this.refreshPlaylistAccess() })
    this.offOffline = offline.onChange(on => on ? this.goOffline() : this.leaveOffline())
    this.offBackfill = trackBackfill.subscribe((fresh) => this.applyBackfill(fresh))
    document.addEventListener('visibilitychange', this.onVisibility)
    window.addEventListener('pagehide', this.onPageHide)
    this.initialQueue = this.restore().finally(() => { this.initialQueue = null })
    void eq.load()
    this.stopSettings = $effect.root(() => {
      let hadOverride = false
      $effect(() => {
        const active = settings.hasProfileOverride('player.volume')
        if (active || hadOverride) {
          const value = settings.effectiveValue('player.volume')
          this.volume = typeof value === 'number' && Number.isFinite(value) ? Math.min(1, Math.max(0, value)) : 0.8
          untrack(() => this.applyVolume())
        }
        hadOverride = active
      })
      $effect(() => {
        const owner = this.accountKey(), server = account.server, epoch = account.sessionGeneration
        const sink = this.output.supported && this.output.issue !== 'lost' ? this.output.current : null
        untrack(() => eq.devices.sync(server, owner, epoch, sink))
      })
      $effect(() => {
        const on = settings.get('audio.normalize'), playing = this.playing
        untrack(() => this.leveler?.setEnabled(on, playing))
      })
      $effect(() => {
        const on = settings.get('audio.normalize'), compensate = settings.get('audio.eq_headroom')
        untrack(() => eq.updateHeadroom(compensate, on))
      })
      let limited = myQuotasOn()
      $effect(() => {
        const enabled = myQuotasOn()
        if (enabled !== limited) {
          limited = enabled
          untrack(() => { void this.refreshPlaylistAccess() })
        }
      })
      // другой аккаунт или выход: очередь прошлого не остаётся следующему
      $effect(() => {
        const key = this.accountKey()
        const scope = settings.verifiedProfileStamp()
        untrack(() => this.onAccountKey(key, scope))
      })
      // При переключении сразу убрать карточку из интеграций. На системное
      // управление и локальное воспроизведение приватность не влияет.
      let hiddenFor: string | undefined
      $effect(() => {
        const hide = this.privatePlayback
        untrack(() => {
          this.updateMedia()
          if (!hide && hiddenFor && hiddenFor === this.snapScope && hiddenFor === settings.verifiedProfileStamp()) this.saveState()
          hiddenFor = hide ? this.snapScope : undefined
        })
      })
      // меню скорости: любое изменение — сразу в звук
      $effect(() => {
        void [tempo.rate, tempo.pitch, tempo.linked, tempo.wet, tempo.space, mySubscription()]
        untrack(() => this.applySpeed())
      })
    })
  }

  /** Полная остановка: при подмене модуля в dev (HMR), иначе старый <audio> играет «вторым потоком». */
  destroy() {
    this.stopSettings?.()
    this.stopSettings = undefined
    this.leveler?.setEnabled(false)
    this.leveler = null
    this.leaveOffline(false)
    this.stopLyricLoop()
    ++this.loadToken
    this.forgetPendingLoad()
    this.endFade()
    this.fixedTempo = null
    this.releaseRoomMix?.()
    this.blend.abort()
    this.hls?.destroy()
    this.hls = null
    for (const d of this.decks) {
      d.pause()
      releaseMse(d)
      d.removeAttribute('src')
      d.load()
    }
    this.audio = null
    this.rateSource = null
    this.decks = []
    this.chains.clear()
    this.playing = false
    this.playbackTimers(false)
    this.snap.schedule()
    document.removeEventListener('visibilitychange', this.onVisibility)
    window.removeEventListener('pagehide', this.onPageHide)
    cancelAnimationFrame(this.raf)
    this.raf = 0
    this.offMedia?.()
    this.offOffline?.()
    this.offBackfill?.()
    this.offPlaylist?.()
    this.offPlaylistSync?.()
    this.playlistEpoch++
    this.afterWake = undefined
    clearTimeout(this.duckRaf)
    this.output.detach()
    this.idleAudio?.dispose()
    this.idleAudio = undefined
    this.macOutput?.dispose()
    this.macOutput = undefined
    this.masterVolume = null
    this.callVolume = null
    void this.ctx?.close()
    this.ctx = null
  }

  private connectAnalyser() {
    try {
      const ctx = new AudioContext()
      // каждый дек → своя цепочка (громкость, изолятор, фильтр, эхо, тон) → общий вход эквалайзера
      const mix = ctx.createGain()
      for (const d of this.decks) {
        const chain = new DeckChain(ctx)
        chain.gain.gain.value = d === this.audio ? 1 : 0
        ctx.createMediaElementSource(d).connect(chain.gain)
        chain.output.connect(mix)
        this.chains.set(d, chain)
      }
      const [first, second] = this.decks.map(d => this.chains.get(d)!.output)
      if (ctx.audioWorklet && first && second) {
        void addLowCorrection(ctx, first, second, mix).catch(() => { /* Деки уже подключены напрямую. */ })
      }
      const analyser = ctx.createAnalyser()
      analyser.fftSize = 2048
      analyser.smoothingTimeConstant = 0.82
      // микс → коррекция наушников (AutoEq) → эквалайзер → выравниватель громкости → пространство и реверб →
      // анализатор волны → выход
      const leveler = new Leveler(ctx)
      const effects = new Effects(ctx)
      const phones = new HeadphoneStage(ctx)
      mix.connect(phones.input)
      headphones.attach(phones)
      eq.connect(ctx, phones.output, leveler.input)
      leveler.node.connect(effects.input)
      effects.output.connect(analyser)
      this.effects = effects
      if (nativeMacAudio) {
        this.idleAudio = new MacIdleAudio(ctx, () => this.decks.some(deck => !deck.paused && !deck.ended))
        this.macOutput = new MacOutput(ctx, kind => void this.powerChanged(kind))
        this.callVolume = ctx.createGain()
        this.callVolume.connect(this.macOutput.input)
      }
      this.masterVolume = connectVolume(analyser, this.callVolume ?? ctx.destination, navigator.platform ?? '')
      if (this.callVolume) this.setCall(this.inCall)
      this.leveler = leveler
      this.ctx = ctx
      this.output.attach(this.macOutput ?? ctx, this.macOutput ?? navigator.mediaDevices)
      this.mix = mix
      this.analyser = analyser
    } catch {
      this.analyser = null
    }
  }

  onTrackEnd(cb: TrackEndHook): () => void {
    this.endHooks.add(cb)
    return () => this.endHooks.delete(cb)
  }

  /** Счётчик времени сета работает локально даже без истории прослушиваний. */
  onPlayedDuration(cb: (ms: number) => void): () => void {
    this.durationHooks.add(cb)
    return () => this.durationHooks.delete(cb)
  }

  // ——— очередь ———

  /** Играть список с трека `index`. `context` — откуда (search, favorites, playlist:<id>…). */
  /** `startMs` — с какой секунды начать первый трек («Продолжить с …» — сразу с позиции, без начала трека). */
  async playList(all: Track[], start: number, context: string | null, title: string | null = null, startMs = 0, prepared?: { ref: string; stream: StreamUrl }) {
    // пропавшие файлы с компьютера в очередь не идут — на них плеер встал бы с ошибкой; в офлайне — и то, чего нет на диске
    const request = ++this.playlistRequest
    const privacy = privateSession.mark()
    const rows = context?.startsWith('album:') ? all.map((row, i) => albumRow(row, context, i + 1))
      : playlistRows(all, ownList(context))
    const limited = rows.some(sourceOf) && myQuotasOn()
    if (limited) {
      const generation = this.intentGeneration
      if (!await this.readRanks(rows) || request !== this.playlistRequest || generation !== this.intentGeneration) return
      if (!this.permits(rows[start])) return toast.show(t('За лимитом этого плейлиста'))
    }
    const { tracks, index } = playableQueue(rows, start, offline.allows)
    if (!tracks.length) return
    const inRoom = isRoomContext(context)
    if (inRoom !== isRoomContext(this.context) || (inRoom && this.context !== context)) {
      this.roomEpoch++
      if (!inRoom) this.setRoomRate(null)
    }
    if (inRoom) {
      // Снимаем очередь только после успешного поиска, до первого изменения дек.
      if (!isRoomContext(this.context)) {
        this.saveState()
        const snap = this.snapshotQueue()
        this.beforeRoom = snap && snap.context !== RECAP_CONTEXT ? {
          snap, session: account.sessionGeneration, untouched: this.restoredUntouched, shuffle: this.shuffle, repeat: this.repeat, fixed: this.fixedTempo,
        } : null
      }
      this.finishPlay()
      this.resetQueueAudio()
    } else {
      this.beforeRoom = null
      if (prepared) this.restoredUntouched = false
      else this.touch()
      this.finishPlay()
    }
    this.playlistEpoch++
    this.accessPending = null
    this.projection.reset()
    this.finishingEntry = null
    this.tracks = tracks
    this.pinnedIds = new Set()
    this.entryIds = this.freshIds(tracks.length)
    this.hiddenQueue = !privateSession.publicSince(privacy)
    // Временная очередь проверки источника не завершает прежний подбор.
    // При отказе restoreQueue вернёт его контекст, если пользователь сам не вышел.
    if (!prepared && this.fixedTempo?.scope !== context) this.fixedTempo = null
    this.context = context
    this.contextTitle = title
    this.autoIndices = new Set()
    this.manualIndices = new Set()
    this.order = makeOrder(tracks.length, index, this.shuffle)
    this.pos = this.shuffle ? 0 : index
    if (limited && tracks.some(row => !this.permits(row, true))) this.projectPlaylist()
    void api.cacheTracks(tracks).catch(() => {})
    // Даже на мгновение не запускаем общую паузу или ещё не наступивший якорь.
    await this.load(!inRoom, startMs, false, 0, prepared, privacy)
  }

  private beforeRoom: {
    snap: QueueSnapshot
    session: number
    untouched: boolean
    shuffle: boolean
    repeat: Repeat
    fixed: { scope: string; target?: FixedTempoTarget } | null
  } | null = null

  /** Отзываем и текущую загрузку, и подготовленную деку. Пустая комната сохраняет право на возврат. */
  resetRoom(context: string, leave: boolean) {
    if (!isRoomContext(context) || this.context !== context) return
    this.pause()
    this.finishPlay()
    this.resetQueueAudio()
    if (!leave) {
      this.context = context
      return
    }
    this.roomEpoch++
    const personal = this.beforeRoom
    this.beforeRoom = null
    if (!personal || personal.session !== account.sessionGeneration) return
    this.shuffle = personal.shuffle
    this.repeat = personal.repeat
    this.fixedTempo = personal.fixed
    this.restoredUntouched = personal.untouched
    void this.restoreQueue(personal.snap, false)
  }

  private provisionalRef: string | null = null
  settledRef(ref: string) { return this.current?.ref === ref && this.provisionalRef !== ref }
  get sharedSessionProtected() {
    return this.crossing || this.blend.started() || this.blend.phase === 'prerolling' ||
      this.fixedTempoActive || isRoomContext(this.context) || isPartyContext(this.context) || this.context === RECAP_CONTEXT ||
      this.context === 'wave' || this.context === 'artist-walk'
  }

  /** Only a user action changes intentGeneration. Internal install/restore cannot invalidate a newer URL. */
  get canShareMoment() {
    return !!this.current && !this.loading && !this.error && !this.via && !this.explicitPreview &&
      !this.provisionalRef && (!this.source || this.current.ref.startsWith(this.source + ':'))
  }

  async playShared(track: Track, stream: StreamUrl, scope: () => string | null, latest: () => boolean, at = 0): Promise<boolean> {
    if (!this.audio || !offline.allows(track) || !track.available || this.sharedSessionProtected) return false
    if (at && (stream.via || stream.preview || !Number.isSafeInteger(at) || at < 0 || at >= track.duration_ms)) return false
    return this.playPrepared(track, stream, scope, latest, undefined, at)
  }

  get transferAvailable() {
    return !this.privatePlayback && !this.inCall && !offline.on && !this.sharedSessionProtected && !this.loading &&
      !this.transitioning && !this.provisionalRef && !this.explicitPreview && !this.via && !this.lyricLoop &&
      (this.blend.phase === 'idle' || this.blend.phase === 'fallback') && !this.installedBuildBlocked
  }

  // Не принимать запоздалое подтверждение за команду пользователя.
  transferPause() {
    const media = this.audio
    const intent = this.intentGeneration
    if (!media || media.paused || !this.playing || !this.transferAvailable) return
    this.pause()
    const epoch = this.playEpoch
    return () => {
      if (this.audio === media && media.paused && this.playEpoch === epoch && this.intentGeneration === intent &&
          !this.installedBuildBlocked && !this.inCall) void this.play(false)
    }
  }

  async receiveTransfer(track: Track, stream: StreamUrl, position: number, valid: () => boolean) {
    if (!this.audio || this.playing || !this.transferAvailable || !valid() || stream.via || stream.preview) return false
    return this.playPrepared(track, stream, () => String(account.sessionGeneration), valid, () => {
      const media = this.audio
      return !!media && !media.paused && !media.error && media.readyState >= 2 && !this.via &&
        Math.abs(media.currentTime * 1000 - position) < 2000
    }, position, 7000)
  }

  private async playPrepared(track: Track, stream: StreamUrl, scope: () => string | null, latest: () => boolean,
    commit?: () => boolean, position = 0, timeout = 15_000): Promise<boolean> {
    const owner = scope(), gen = this.intentGeneration, before = this.snapshotQueue(), wasPlaying = this.playing
    const pauseAtStart = this.pauseGeneration
    const owns = () => gen === this.intentGeneration && owner === scope()
    this.provisionalRef = track.ref
    let timer: ReturnType<typeof setTimeout> | undefined
    try {
      const accepted = await Promise.race([
        this.playList([track], 0, null, null, position, { ref: track.ref, stream }).then(() => true, () => false),
        new Promise<false>(resolve => { timer = setTimeout(() => resolve(false), timeout) }),
      ])
      if (!owns() || this.current?.ref !== track.ref) return false
      if (accepted && latest() && !this.error && !this.fallbackNeeded && offline.allows(track) && (!commit || commit())) {
        this.provisionalRef = null
        this.saveState()
        return true
      }
      if (before) {
        await this.restoreQueue(before, false)
        if (wasPlaying && pauseAtStart === this.pauseGeneration && owns() && this.current?.ref === before.tracks[before.order[before.pos]]?.ref) await this.play(false)
      } else this.resetQueueAudio()
      return false
    } finally { clearTimeout(timer); this.provisionalRef = null }
  }

  async launchFixedTempo(seed: Track, upcoming: Track[], scope: string, title: string, target?: FixedTempoTarget,
    prepared?: { stream: StreamUrl; latest: () => boolean }): Promise<boolean> {
    if (!scope.startsWith('tempo:') || this.loading || this.crossing || this.blend.started() || isRoomContext(this.context)) return false
    if (!this.audio || this.provisionalRef || !offline.allows(seed) || !seed.available) return false
    const commit = () => {
      const media = this.audio
      if (this.current?.ref !== seed.ref || !media || this.ended || media.error || media.readyState < 2) return false
      const { tracks } = playableQueue([seed, ...upcoming], 0, track => track.available && offline.allows(track))
      if (tracks.length < 2 || tracks[0].ref !== seed.ref) return false
      this.installTempoQueue(tracks, scope, title, target)
      return true
    }
    if (this.current?.ref === seed.ref) return commit()
    if (!prepared || !prepared.latest() || isPartyContext(this.context) || this.context === RECAP_CONTEXT) return false
    return this.playPrepared(seed, prepared.stream, () => String(account.sessionGeneration), prepared.latest, commit)
  }

  private installTempoQueue(tracks: Track[], scope: string, title: string, target?: FixedTempoTarget) {
    this.fixedTempo = { scope, target }
    this.shuffle = false
    // Keep the live media element, clock, play/pause state and current listening entry.
    this.touch()
    this.blend.cancel()
    this.endFade()
    const currentEntryId = this.syncedIds()[this.order[this.pos]]
    this.projection.reset()
    this.tracks = [this.current!, ...tracks.slice(1)]
    this.pinnedIds = new Set()
    this.entryIds = [currentEntryId, ...this.freshIds(tracks.length - 1)]
    this.order = this.tracks.map((_, i) => i)
    this.pos = 0
    this.context = scope
    this.contextTitle = title
    this.autoIndices = new Set()
    this.manualIndices = new Set()
    this.applySpeed(true)
    this.saveState()
  }

  /** «Перемешать»: включить перемешивание и начать со случайного трека. */
  async playShuffled(tracks: Track[], context: string | null, title: string | null = null) {
    if (!tracks.length) return
    this.shuffle = true
    await this.playList(tracks, Math.floor(Math.random() * tracks.length), context, title)
  }

  /** «Следующим» (`next`) или «В очередь» (в конец, но перед похожими автоплея). Пустая очередь —
   *  сразу играет. `auto` — обычный автоплей с отметкой; `atTail` — фоновая порция Mix/темпа
   *  без отметки автоплея и без изменения последнего явного запроса подбора. */
  async addToQueue(all: Track[], next: boolean | 'album' | 'manual', auto = false, atTail = false,
    added?: (undo?: () => void) => void) {
    const anchor = this.entryIds[this.order[this.pos]], session = account.sessionGeneration
    const limited = all.some(sourceOf) && myQuotasOn()
    if (limited) {
      const request = this.playlistRequest
      if (!await this.readRanks(all) || request !== this.playlistRequest) return
    }
    if (session !== account.sessionGeneration) return
    const planned = typeof next === 'string'
    if (planned && (anchor === undefined || anchor !== this.entryIds[this.order[this.pos]] || !this.canPlan(next))) return
    const { tracks } = playableQueue(all, 0, row => this.permits(row, limited) && offline.allows(row))
    if (!tracks.length) return
    if (!this.current) {
      await this.playList(tracks, 0, 'queue')
      if (session === account.sessionGeneration && this.current) added?.()
      return
    }
    if (this.privatePlayback) this.hiddenQueue = true
    this.touch(!auto && !atTail)
    void api.cacheTracks(tracks).catch(() => {})
    const order = this.order
    const pos = this.pos
    const list = this.tracks.slice()
    const ids = this.syncedIds()
    if (next && !auto && !atTail && isPartyContext(this.context)) {
      const hold = this.protectPartyNext
      // Одинаковая песня в другом источнике не заменяет заказанное вхождение.
      const key = myQuotasOn() ? (row: Track) => {
        const from = sourceOf(row)
        return from ? JSON.stringify([from.playlist, from.item, row.ref]) : row.ref
      } : undefined
      const edit = partyNext(list, order, pos, this.manualIndices, this.autoIndices, tracks, hold, key)
      this.manualIndices = edit.marked
      if (edit.added.length) this.tracks = [...list, ...edit.added]
      this.entryIds = [...ids, ...this.freshIds(edit.added.length)]
      this.order = edit.order
      this.saveState()
      added?.()
      return
    }
    // первое ещё не игравшее похожее автоплея — свои треки встают перед ним
    // Mix и режим темпа считают стык по хвосту очереди, включая восстановленные отметки автоплея.
    const firstAuto = next || auto || atTail ? -1 : order.findIndex((i, k) => k > pos && this.autoIndices.has(i))
    const first = list.length
    const at = next ? plannedSlot(this, order, next === true ? 'next' : next) : firstAuto >= 0 ? firstAuto : order.length
    if (at === null) return
    const marked = new Set(auto ? this.autoIndices : this.manualIndices)
    for (const t of tracks) {
      if (auto || !atTail) marked.add(list.length)
      list.push(t)
      ids.push(++this.lastEntryId)
    }
    if (auto) this.autoIndices = marked
    else if (!atTail) this.manualIndices = marked
    this.tracks = list
    this.entryIds = ids
    this.order = insertBatch(order, at, first, tracks.length)
    this.saveState()
    if (added) {
      const inserted = new Set(ids.slice(first))
      const scope = this.snapScope, epoch = this.playlistEpoch
      // Исходный индекс после перестановки ненадёжен. Удаляем лишь добавленные
      // вхождения, оставляя принятые деки, историю и последующие добавления.
      added(isRoomContext(this.context) ? undefined : () => {
        if (session !== account.sessionGeneration || scope !== this.snapScope || epoch !== this.playlistEpoch) return
        if (!this.dropEntries((_, i) => inserted.has(this.entryIds[i]), this.firstEditable - this.pos - 1).length) return
        this.touch()
        this.saveState()
      })
    }
    if (next && this.repeatMode === 'one') this.explainRepeat()
  }

  canPlan(where: Placement, id?: number) {
    if (!this.current || isRoomContext(this.context) || isPartyContext(this.context) || this.context === RECAP_CONTEXT) return false
    const order = id === undefined ? this.order : this.order.filter(i => this.entryIds[i] !== id)
    return plannedSlot(this, order, where) !== null
  }

  private explainRepeat() {
    toast.show(t('Повтор трека включён. Для перехода нажми «Далее».'))
  }

  /** Принимаем B до конца передачи дек. В promoting она уже текущая. */
  private get protectPartyNext() {
    return isPartyContext(this.context) && (this.blend.phase === 'prerolling' || this.blend.phase === 'running')
  }

  partyEntryHeld(at: number, id?: number) {
    if (!this.protectPartyNext) return false
    const head = this.order[this.pos + 1]
    return head !== undefined && (id === undefined ? at === 0 : id === this.entryIds[head])
  }

  /** Внутри очереди переносим точное вхождение. Вне очереди добавляем новое. */
  playNextFromMenu(track: Track, id?: number, where: Placement = 'next') {
    if (id === undefined) return this.addToQueue([track], where === 'next' ? true : where)
    const i = upcomingIndex(this.order, this.pos, this.entryIds, id)
    if (i === undefined || this.tracks[i].ref !== track.ref || this.partyEntryHeld(0, id)) return
    const party = isPartyContext(this.context)
    if (!party && (!this.canPlan(where, id) || this.order.indexOf(i) < this.firstEditable)) return
    if (!offline.allows(this.tracks[i]) || !this.permits(this.tracks[i])) return
    const order = this.order.filter(index => index !== i)
    const at = party ? this.pos + (this.protectPartyNext ? 2 : 1) : plannedSlot(this, order, where)
    if (at === null) return
    order.splice(at, 0, i)
    this.touch()
    if (this.autoIndices.has(i)) {
      const auto = new Set(this.autoIndices)
      auto.delete(i)
      this.autoIndices = auto
    }
    this.manualIndices = new Set(this.manualIndices).add(i)
    this.order = order
    this.saveState()
    if (this.repeatMode === 'one') this.explainRepeat()
  }

  /** Пока меню открыто, строка могла сдвинуться, уйти в «Ранее» или исчезнуть. */
  removeUpcomingEntry(id: number) {
    const index = this.entryIds.indexOf(id)
    if (index < 0) return
    const at = this.order.indexOf(index, this.pos + 1)
    if (at > this.pos) this.removeUpcoming(at - this.pos - 1, id)
  }

  /** Во время передачи управление второй декой остаётся у Blend. */
  get firstEditable() {
    return this.pos + (this.crossing || this.blend.phase === 'prerolling' || this.blend.phase === 'running' ? 2 : 1)
  }

  get editableEntries() {
    if (!this.current || this.entryIds.length !== this.tracks.length || isRoomContext(this.context)) return []
    return this.order.slice(this.firstEditable).map(i => this.entryIds[i])
  }

  private editableRows(): EditRow[] {
    return this.order.slice(this.firstEditable).map(i => ({
      id: this.entryIds[i], track: this.tracks[i], manual: this.manualIndices.has(i), auto: this.autoIndices.has(i),
    }))
  }

  // Перестраиваем только будущие позиции. Состояние аудио и указатель на текущий трек не трогаем.
  private installTail(rows: EditRow[]) {
    rows = rows.filter(row => this.permits(row.track))
    const head = this.order.slice(0, this.firstEditable)
    const ids = this.entryIds.slice()
    const byID = new Map(ids.map((id, i) => [id, i]))
    const tracks = this.tracks.slice()
    const manual = new Set(this.manualIndices)
    const auto = new Set(this.autoIndices)
    const order = head.concat(rows.map(row => {
      const found = byID.get(row.id)
      if (found !== undefined) return found
      const i = tracks.length
      if (row.manual) manual.add(i)
      if (row.auto) auto.add(i)
      tracks.push(row.track)
      ids.push(row.id)
      return i
    }))
    this.touch()
    if (tracks.length !== this.tracks.length) {
      this.tracks = tracks
      this.entryIds = ids
      this.manualIndices = manual
      this.autoIndices = auto
    }
    this.order = order
    this.saveState()
  }

  editUpcoming(selection: ReadonlySet<number>, action: QueueChange) {
    if (!this.editableEntries.length) return false
    const edit = editTail(this.entryIds[this.order[this.pos]], this.editableRows(), selection, action)
    if (!edit) return false
    const owner = account.sessionGeneration, context = this.context, scope = this.snapScope
    if (action === 'remove') {
      this.touch()
      this.dropEntries((_, i) => selection.has(this.entryIds[i]), this.firstEditable - this.pos - 1)
      this.saveState()
    } else this.installTail(edit.result)
    const undo = () => {
      if (owner !== account.sessionGeneration || context !== this.context || scope !== this.snapScope) return
      const head = this.order.slice(0, this.firstEditable).map(i => this.entryIds[i])
      const result = undoTail(edit, head, this.editableRows(), track =>
        track.available && !removedTracks.refs.has(track.ref) && offline.allows(track))
      if (result) this.installTail(result)
    }
    toast.show(t('Очередь изменена'), 8000, { label: t('Отменить'), run: undo })
    return true
  }

  /** Убрать трек из «Далее» (номер в upNext) — меню трека в очереди. */
  removeUpcoming(upNextIndex: number, id?: number) {
    if (this.partyEntryHeld(upNextIndex, id)) return
    const idx = id === undefined ? this.order[this.pos + 1 + upNextIndex]
      : upcomingIndex(this.order, this.pos, this.entryIds, id)
    if (idx === undefined) return
    if (this.entryIds[idx] !== undefined && !isRoomContext(this.context)) {
      this.editUpcoming(new Set([this.entryIds[idx]]), 'remove')
      return
    }
    this.touch()
    this.dropEntries((_, i) => i === idx)
    this.saveState()
  }

  /** Убрать из «Далее» похожие автоплея (тумблер выключили). Текущий и сыгранные остаются. */
  dropAuto() {
    const auto = this.autoIndices
    if (!auto.size) return
    // dropEntries уже перенёс метки оставшихся строк. История и текущая не меняют происхождение.
    if (!this.dropEntries((_, i) => auto.has(i) && !this.pinnedIds.has(this.entryIds[i])).length) return
    this.touch()
    this.saveState()
  }

  /** Убрать из «Далее» ещё не игравшие треки, подходящие под `drop`, кроме `keep` ближайших
   *  (волна после серии пропусков: очередь подбиралась под вкус, которого сейчас нет). Вернёт убранные. */
  dropUpNext(keep: number, drop: (t: Track, index: number) => boolean, byUser = true): Track[] {
    return this.dropUpNextImpl(keep, drop, byUser)
  }

  /** `byUser` — действие пользователя: снимает «не слать серверу после восстановления». Автоматическая чистка
   *  (уход в офлайн) флаг не трогает. */
  private dropUpNextImpl(keep: number, drop: (t: Track, index: number) => boolean, byUser: boolean): Track[] {
    const dropped = this.dropEntries(drop, byUser && this.protectPartyNext ? Math.max(keep, 1) : keep)
    if (dropped.length) {
      if (byUser) this.touch()
      this.saveState()
    }
    return dropped
  }

  /** Включили офлайн-режим: из «Далее» уходит то, чего нет на диске; текущий такой трек затухает и встаёт
   *  на паузу (следующий сам не включается — `docs/OFFLINE.md` §15). */
  private offlineFade: ReturnType<typeof setTimeout> | null = null

  private leaveOffline(restore = true) {
    if (this.offlineFade === null) return
    clearTimeout(this.offlineFade)
    this.offlineFade = null
    if (restore) {
      this.hls?.startLoad()
      this.gainTo(this.audio, 1, 0.12)
    }
  }

  private goOffline() {
    this.leaveOffline()
    const from = this.fading?.fromId
    const prev = from === undefined ? undefined : this.tracks[this.entryIds.indexOf(from)]
    if (prev && offline.allows(prev) && this.permits(prev) && this.current && !offline.allows(this.current)) {
      this.keepAudibleDeck()
    }
    if (this.fading && (!prev || !offline.allows(prev))) this.endFade()
    const next = this.tracks[this.order[this.pos + 1]]
    if (next && !offline.allows(next)) this.blend.abort()
    this.warmedFor = null
    this.dropUpNextImpl(0, (t) => !offline.allows(t), false)
    const cur = this.current
    if (!cur) return
    if (offline.allows(cur)) {
      // Запрос старого источника мог уйти до смены режима. Открываем уже
      // скачанное по тому же вхождению, сохраняя паузу и последнюю перемотку.
      const pending = this.pendingLoad
      if (pending && !pending.issued && !isLocalRef(cur.ref) && !this.streamInfo?.signal?.cached) {
        void this.load(pending.autoplay, pending.startMs)
      }
      return
    }
    this.blend.abort()
    this.stopLyricLoop()
    if (this.pendingLoad || !this.playing || this.audio?.paused) return this.finishOffline()
    this.hls?.stopLoad()
    const token = this.loadToken
    this.gainTo(this.audio, 0, OFFLINE_FADE_SEC)
    this.offlineFade = setTimeout(() => {
      this.offlineFade = null
      if (token !== this.loadToken || this.current !== cur) return
      if (offline.allows(cur)) this.gainTo(this.audio, 1, 0.12)
      else this.finishOffline()
    }, OFFLINE_FADE_SEC * 1000)
  }

  private finishOffline() {
    this.leaveOffline(false)
    this.pause()
    this.releaseSource()
    this.setPlaying(false)
  }

  /** Новые id для `n` элементов очереди. */
  private freshIds(n: number): number[] {
    return Array.from({ length: n }, () => ++this.lastEntryId)
  }

  /** id элементов очереди той же длины, что `tracks` (копия; не совпало — выдать новые). */
  private syncedIds(): number[] {
    return this.entryIds.length === this.tracks.length ? this.entryIds.slice() : this.freshIds(this.tracks.length)
  }

  /** Убрать из «Далее» не игравшие треки под `drop` (с номером в `tracks`), id уходят вместе с ними. */
  private dropEntries(drop: (t: Track, index: number) => boolean, keep = 0): Track[] {
    const ids = this.syncedIds()
    const rows = this.tracks.map((tr, i) => ({ tr, i, id: ids[i] }))
    const out = dropUpcoming(rows, this.order, this.pos, (x) => drop(x.tr, x.i), keep)
    if (!out.dropped.length) return []
    const remap = (indices: ReadonlySet<number>) => indices.size
      ? new Set(out.tracks.flatMap((x, i) => indices.has(x.i) ? [i] : [])) : new Set<number>()
    this.autoIndices = remap(this.autoIndices)
    this.manualIndices = remap(this.manualIndices)
    this.tracks = out.tracks.map((x) => x.tr)
    this.entryIds = out.tracks.map((x) => x.id)
    this.order = out.order
    return out.dropped.map((x) => x.tr)
  }

  /** Перейти к треку из «Далее» (номер в upNext). */
  async jumpTo(upNextIndex: number) {
    await this.playPos(this.pos + 1 + upNextIndex)
  }

  /** Сыграть трек с позиции `p` в порядке воспроизведения (строки «Ранее» и «Далее» в очереди). */
  async playPos(p: number, expectedId?: number) {
    if (!Number.isInteger(p) || p < 0 || p >= this.order.length) return
    if (expectedId !== undefined && this.entryIds[this.order[p]] !== expectedId) return
    if (!this.permits(this.tracks[this.order[p]])) return
    this.touch()
    this.finishPlay(true)
    this.pos = p
    await this.load(true)
  }

  async next(manual = true) {
    if (manual && this.routeRoomCommand('next')) return
    const privacy = privateSession.mark()
    if (this.accessPending) {
      const generation = this.intentGeneration, id = this.entryIds[this.order[this.pos]]
      if (!await this.accessPending || generation !== this.intentGeneration || id !== this.entryIds[this.order[this.pos]]) return
    }
    action('next')
    this.touch(manual)
    // идёт сведение и B уже звучит — он сразу становится текущим (§6.4)
    if (this.blend.started()) this.finishPlay(manual)
    if (this.blend.finishNow()) return
    const p = nextPos(this.pos, this.order.length, this.repeatMode, manual)
    const last = this.current
    this.finishPlay(manual)
    if (p === null && this.finishingEntry !== null) {
      this.pause()
      return
    }
    if (p === null && last && !this.fixedTempoActive && this.onQueueEnd?.(last)) return
    if (p === null) {
      this.pause()
      this.seek(0, manual)
      this.ended = true
      return
    }
    this.pos = p
    await this.load(true, 0, false, 0, undefined, privacy)
  }

  async prev() {
    if (this.routeRoomCommand('prev')) return
    this.touch()
    if (this.finishingEntry === null && this.positionMs > 3000) return this.seek(0)
    // на первой позиции — только в начало трека: без перезагрузки, «пропуска» и разворота на конец
    if (this.pos <= 0) {
      this.seek(0)
      if (this.ended) void this.play() // после конца очереди «назад» снова играет первый трек
      return
    }
    this.finishPlay()
    this.pos = prevPos(this.pos, this.order.length, this.repeat)
    await this.load(true)
  }

  toggleShuffle() {
    this.touch()
    this.shuffle = !this.shuffle
    const cur = this.order[this.pos] ?? 0
    if (this.pinRanks.size) {
      const front = this.order.slice(this.pos + 1).filter((i, n) =>
        this.pos + 1 + n < this.firstEditable || this.pinRanks.has(this.entryIds[i]))
      const next = orderWithPins(this.tracks, cur, front, this.shuffle)
      this.order = next.order
      this.pos = next.pos
    } else {
      this.order = makeOrder(this.tracks.length, cur, this.shuffle)
      this.pos = this.shuffle ? 0 : cur
    }
    this.saveState()
  }

  cycleRepeat() {
    this.touch()
    this.repeat = nextRepeat(this.repeat)
    this.saveState()
  }

  // ——— управление ———

  /** «Играть из» поменяли у играющего трека — тот же трек заново с того же места, уже из выбранного сервиса. */
  async sourceChanged(ref: string) {
    action('source')
    if (this.current?.ref !== ref) return
    // Пока ищем ссылку, повторный выбор сохраняет последнюю паузу и перемотку.
    const pending = this.pendingLoad
    await this.load(!isRoomContext(this.context) && (pending?.autoplay ?? (this.playing || this.loading)),
      pending?.startMs ?? this.positionMs)
  }

  async play(user = true) {
    if (this.installedBuildBlocked || (user && this.routeRoomCommand('play'))) return
    if (this.current && !offline.allows(this.current)) return
    action('play')
    if (!this.audio || !this.current || !this.permits(this.current)) return
    if (user) this.touch()
    const pending = this.pendingLoad
    if (pending) {
      const joining = !pending.issued || pending.autoplay
      pending.autoplay = true
      if (joining) return pending.done
    }
    const a = this.audio
    // После сбоя в деке остаётся мёртвый источник: играть его бесполезно, нужна свежая ссылка с того же места.
    if (!a.src || (user && this.error)) return this.load(true, this.positionMs)
    if (this.blockYandexPreview(a)) return
    const epoch = ++this.playEpoch, token = this.loadToken
    const owns = () => this.playEpoch === epoch && this.loadToken === token && this.audio === a && !this.installedBuildBlocked && this.permits(this.current)
    try {
      if (nativeMacAudio) this.resumeContext()
      await playEl(a, owns)
      if (owns()) this.blend.resume()
    } catch (e) {
      if (owns()) this.onError(errorText(e))
    }
  }

  /** Revocation stops sound without clearing the queue, position, or account data. */
  setInstalledBuildBlocked(blocked: boolean) {
    if (this.installedBuildBlocked === blocked) return
    this.installedBuildBlocked = blocked
    if (!blocked || !this.audio) return
    this.stopLyricLoop()
    this.loadToken++
    this.loading = false
    this.loadProgress = null
    this.commandHook?.('pause')
    this.blend.abort()
    this.pause()
    if (this.pendingLoad) {
      this.forgetPendingLoad()
      this.hls?.destroy()
      this.hls = null
      releaseMse(this.audio)
      this.audio.removeAttribute('src')
      this.audio.load()
    }
    for (const deck of this.decks) deck.pause()
  }

  // Пауза запрещает автозапуск выбранного B, даже если подготовка завершилась позже.
  pauseGeneration = 0
  pause() {
    ++this.pauseGeneration
    action('pause')
    ++this.playEpoch
    const pausedBeforeStart = !!this.pendingLoad && this.audio?.paused
    if (this.pendingLoad) this.pendingLoad.autoplay = false
    this.blend.pause()
    this.endFade()
    this.endGlide(true)
    this.audio?.pause()
    // B мог еще ни разу не играть: pause-события от него не будет, а playing оставался от A.
    if (pausedBeforeStart && this.playing) this.setPlaying(false)
    if (this.finishingEntry !== null) this.projectPlaylist()
  }

  /** Пауза только на этом устройстве (таймер сна): комната играет дальше и не включает музыку здесь обратно. */
  pauseHere() {
    this.routeRoomCommand('pause-here')
    this.pause()
  }

  toggle() {
    if (this.routeRoomCommand('toggle')) return
    if (this.playing) this.pause()
    else void this.play()
  }

  /** Крючок режима клипа (`lib/clips/session.svelte.ts`): пока источник — видео, команды пользователя
   *  (медиаклавиши, пульт, мини-плеер, быстрое окно) идут ему, а не музыке. `true` — команду забрали. */
  commandHook: ((cmd: PlayerCommand) => boolean) | null = null
  roomCommandHook: ((context: string, cmd: PlayerCommand | RoomOnlyCommand, ms?: number) => void) | null = null

  /** Служебные паузы, автопереходы и подстройка к якорю не меняют общий транспорт. */
  private routeRoomCommand(cmd: PlayerCommand | RoomOnlyCommand, ms?: number): boolean {
    const context = this.context
    if (!context || !isRoomContext(context)) return false
    if (ms === undefined) this.roomCommandHook?.(context, cmd)
    else this.roomCommandHook?.(context, cmd, ms)
    return true
  }

  /** Пока источник — видео, «играет» для медиапанели Windows — состояние видео (музыка там на паузе); null — своё. */
  mediaPlayingHook: (() => boolean | null) | null = null

  /** Перечитать медиапанель Windows (режим клипа: видео встало или пошло). */
  refreshMedia() { this.updateMedia() }

  /** Команда пользователя «извне» панели плеера: сначала режим клипа, потом сам плеер. */
  command(cmd: PlayerCommand): void | Promise<void> {
    if (this.installedBuildBlocked && cmd !== 'pause') return
    if (this.commandHook?.(cmd)) return
    switch (cmd) {
      case 'play': return this.play()
      case 'pause':
        if (!this.routeRoomCommand('pause')) this.pause()
        return
      case 'toggle': return this.toggle()
      case 'next': return this.next()
      case 'prev': return this.prev()
    }
  }

  /** Повтор фрагмента текста принадлежит конкретному вхождению и деку, не очереди. */
  lyricLoop = $state.raw<{
    startMs: number; endMs: number; entry: number; ref: string; deck: HTMLAudioElement
  } | null>(null)

  /** Закладки принадлежат фактически звучащей версии и подтверждённому владельцу на этом устройстве. */
  get bookmarkSource() {
    const owner = this.bookmarkOwner, row = this.current, deck = this.speedDeck
    const entry = this.entryIds[this.order[this.pos]]
    if (!owner || !row || !deck || !entry || !this.canLoopLyrics || !this.permits(row) ||
        this.explicitPreview || this.provisionalRef || this.error || !Number.isFinite(this.durationMs)) return null
    return {owner,entry,deck,ref:this.via?.ref ?? row.ref,duration:Math.round(this.durationMs)}
  }

  get canLoopLyrics() {
    return !!this.speedDeck && !this.loading && !this.transitioning && !isRoomContext(this.context)
      && !this.installedBuildBlocked && this.mediaPlayingHook?.() == null && this.durationMs > 0
  }

  startLyricLoop(startMs: number, endMs: number) {
    if (!this.permits(this.current)) return false
    const deck = this.speedDeck
    const ref = this.current?.ref
    if (!deck || !ref || !this.canLoopLyrics || !Number.isFinite(startMs) || !Number.isFinite(endMs)
        || startMs < 0 || endMs - startMs < 100 || endMs > this.durationMs) return false
    this.lyricLoop = { startMs, endMs, entry: this.entryIds[this.order[this.pos]], ref, deck }
    this.seek(startMs)
    if (!this.playing) void this.play()
    return true
  }

  stopLyricLoop() {
    this.lyricLoop = null
  }

  /** Смотрим на дек, а не на прогноз часов. В фоне вместо кадров остаётся timeupdate.
   *  Финальный ended иногда приходит после pause, поэтому возвращаем воспроизведение. */
  private repeatLyrics() {
    const loop = this.lyricLoop
    if (!loop) return false
    const a = loop.deck
    if (a !== this.speedDeck || this.entryIds[this.order[this.pos]] !== loop.entry
        || this.current?.ref !== loop.ref || this.mediaPlayingHook?.() != null
        || loop.endMs > this.durationMs || (a.ended && a.currentTime * 1000 + 50 < loop.endMs)
        || isRoomContext(this.context)) {
      this.stopLyricLoop()
      return false
    }
    const ended = a.ended
    if (!ended && (a.paused || a.seeking || a.currentTime * 1000 < loop.endMs)) return false
    // Не сохраняем очередь и не создаём новое прослушивание на каждом обороте.
    a.currentTime = loop.startMs / 1000
    this.lastTick = loop.startMs
    this.place(loop.startMs)
    if (ended) void this.play(false)
    return true
  }

  seek(ms: number, user = true, preview?: { expected: NextPlan<Track>; scope: string }) {
    if (!this.permits(this.current)) return
    if (preview && this.blendPlanScope !== preview.scope) return
    if ((user && this.routeRoomCommand('seek', ms)) || !this.audio) return
    if (preview && !this.blend.cancelForPreview(preview.expected, preview.scope, this.intentGeneration + 1)) return
    this.touch(user)
    const max = this.durationMs || this.current?.duration_ms || 0
    const t = Math.max(0, Math.min(ms, max))
    if (this.lyricLoop && (t < this.lyricLoop.startMs || t >= this.lyricLoop.endMs)) this.stopLyricLoop()
    if (this.pendingLoad) this.pendingLoad.startMs = t
    if (!preview) this.blend.cancel()
    this.endFade()
    this.endGlide(true)
    this.place(t)
    if (this.audio.src) this.audio.currentTime = t / 1000
    this.saveState()
    this.updateMedia()
  }

  setVolume(v: number) {
    const next = Math.max(0, Math.min(1, v))
    if (settings.editProfileOverride('player.volume', next)) return
    this.volume = next
    this.applyVolume()
    void api.setSetting('player.volume', next).catch(() => {})
  }

  readonly output = new OutputDevice(() => {
    // Даже при остановленных деках могут ждать ответа запуск плейлиста и Next.
    this.intentGeneration++
    this.recommendationIntentGeneration++
    this.playlistRequest++
    // Останавливаем и повторное выравнивание комнаты, даже если B ещё загружается.
    this.routeRoomCommand('output-lost')
    if (!this.playing && !this.loading && !this.pendingLoad?.autoplay && this.decks.every(d => d.paused)) return
    this.commandHook?.('pause')
    this.pause()
    for (const deck of this.decks) deck.pause()
    toast.show(t('Аудиовыход изменился. Проверь громкость перед воспроизведением.'))
  })

  // ——— внутреннее ———

  private applyVolume() {
    // квадрат — громкость на слух ровнее, чем линейная; duckK — приглушение на время звонка
    const level = this.volume * this.volume * this.sleepK * this.recapK
    // На Mac звонок приглушает Web Audio отдельным узлом. Повторяем его только для прямого выхода.
    if (this.callVolume) applyOutputVolume(this.masterVolume, this.decks, level, this.duckK)
    else applyOutputVolume(this.masterVolume, this.decks, level * this.duckK)
  }

  /** Множитель громкости таймера сна (`sleep.svelte.ts`): плавно гасит звук перед паузой. */
  private sleepK = 1

  setSleepFade(k: number) {
    this.sleepK = Math.max(0, Math.min(1, k))
    this.applyVolume()
  }

  /** Множитель громкости музыки итогов (`lib/recap-music-run.svelte.ts`): плавный вход и затухание. */
  private recapK = 1

  setRecapFade(k: number) {
    this.recapK = Math.max(0, Math.min(1, k))
    this.applyVolume()
  }

  /** Снимок очереди — чтобы после итогов вернуть то, что играло (`restoreQueue`). Пустой плеер — null. */
  snapshotQueue(): QueueSnapshot | null {
    if (!this.current) return null
    const q = this.projection.complete(this.queueSlice())
    return {
      ...(this.privatePlayback && { hiddenTrack: true }),
      ...(this.privateQueue && { hiddenQueue: true }),
      tracks: q.tracks.slice(),
      order: q.order.slice(),
      pos: q.pos,
      entryIds: q.entryIds.slice(),
      positionMs: this.positionMs,
      context: this.context,
      contextTitle: this.contextTitle,
      autoIndices: new Set(q.autoIndices),
      manualIndices: new Set(q.manualIndices),
      pinnedIndices: this.pinIndices(q),
      autoRefs: new Set(this.autoRefs),
    }
  }

  /** Записать состояние сразу (перед итогами — свежая позиция трека). */
  saveNow() {
    this.saveState()
  }

  /** Вернуть очередь из снимка: тот же трек, позиция и порядок, всегда на паузе. */
  async restoreQueue(snap: QueueSnapshot, user = true) {
    if (user) this.touch()
    const privacy = snap.hiddenTrack ? null : privateSession.mark()
    const request = ++this.playlistRequest
    try {
      const limited = snap.tracks.some(sourceOf) && myQuotasOn()
      if (limited && (!await this.readRanks(snap.tracks) || request !== this.playlistRequest)) return
      this.finishPlay()
      this.projection.reset()
      this.finishingEntry = null
      this.tracks = snap.tracks.slice()
      this.entryIds = snap.entryIds.length === snap.tracks.length ? snap.entryIds.slice() : this.freshIds(snap.tracks.length)
      this.order = snap.order.slice()
      this.pos = snap.pos
      if (this.fixedTempo?.scope !== snap.context) this.fixedTempo = null
      this.context = snap.context
      this.contextTitle = snap.contextTitle
      this.autoIndices = new Set(snap.autoIndices)
      this.manualIndices = new Set(snap.manualIndices)
      this.pinnedIds = new Set([...(snap.pinnedIndices ?? [])].map(i => this.entryIds[i]))
      const moved = limited && snap.tracks.some(row => !this.permits(row, true)) && this.projectPlaylist()
      this.hiddenQueue = !!snap.hiddenQueue || !privateSession.publicSince(privacy)
      this.bindPrivacy(privacy)
      if (this.current) await this.load(false, moved ? 0 : snap.positionMs, false, 0, undefined, privacy)
    } finally {
      this.setRecapFade(1)
    }
  }

  /** Множитель громкости на время звонка: плавно 1 ↔ 0.2 за ~0.8 с. */
  private duckK = 1
  private duckRaf = 0
  /** Идёт ли звонок (calls.rs шлёт `call:active`, когда микрофон занят другим приложением). */
  inCall = $state(false)

  setCall(on: boolean) {
    this.inCall = on
    const target = on && settings.get('audio.duck_calls') ? 0.2 : 1
    // таймер, а не кадры: окно может быть свёрнуто в трей, а кадры там не идут
    clearTimeout(this.duckRaf)
    if (this.callVolume) {
      this.duckK = target
      setCallGain(this.callVolume, target < 1)
      this.applyVolume()
      return
    }
    const from = this.duckK
    const t0 = performance.now()
    const step = () => {
      const k = Math.min(1, (performance.now() - t0) / 800)
      this.duckK = from + (target - from) * (1 - (1 - k) ** 3)
      this.applyVolume()
      if (k < 1) this.duckRaf = window.setTimeout(step, 30)
    }
    step()
  }

  /** Скорость, тон и реверб из меню скорости (`tempo.svelte.ts`). Тон связан со скоростью — его
   *  двигает сам <audio> (slowed / sped up); не связан — <audio> держит тон, а сдвиг делает цепочка
   *  активного дека (затухающий дек при переходе держит тон своего трека). */
  private applySpeed(glide = false) {
    if (!this.audio) return
    // Sonar Deep (docs/DEEP.md): пространство с 3D и реверб — с подпиской, когда сервер включил оплату
    const sub = mySubscription()
    const space = gatedSpace(tempo.space, sub)
    this.effects?.setReverb(withSpaceReverb(gatedReverb(tempo.reverbOn, sub) ? tempo.reverb : 0, space))
    this.effects?.setSpace(space)
    if (this.blendHeld) return
    // В комнате общая скорость и поправка дрейфа, без личной смены тона.
    const { room, rate } = this.speedPlan
    const inRoom = room !== null
    const el = this.audio
    // идущий выезд после сведения не рвём прыжком: приехал свой звук трека — выезд идёт к новой цели от текущей скорости
    const step = planSpeed(el.playbackRate, rate, this.glide?.el === el ? this.glide.to : null, glide, el.paused)
    // тон и базовая скорость — и при `keep`: связь тона могли переключить, пока выезд ещё идёт
    syncSpeedFlags(el, inRoom || !tempo.linked, rate)
    if (step !== 'keep') {
      this.endGlide(false)
      if (step === 'glide') this.startGlide(el, rate)
      else if (el.playbackRate !== rate) el.playbackRate = rate
    }
    const userPitch = tempo.linked ? 0 : tempo.pitch
    void this.chains.get(this.audio)?.setUserPitch(inRoom ? 1 : pitchRatio(userPitch))
  }

  /** Идущий выезд скорости после сведения (`rate-glide.ts`): дек, цель и таймер шагов. */
  private glide: { el: HTMLAudioElement; to: number; timer: number } | null = null

  private startGlide(el: HTMLAudioElement, to: number) {
    const from = el.playbackRate
    const t0 = performance.now()
    const g = { el, to, timer: 0 }
    this.glide = g
    // таймер, а не кадры: окно может быть свёрнуто в трей, а кадры там не идут
    const step = () => {
      if (this.glide !== g) return
      const elapsed = performance.now() - t0
      el.playbackRate = glideRate(from, to, elapsed)
      if (elapsed < GLIDE_MS) g.timer = window.setTimeout(step, GLIDE_STEP_MS)
      else this.glide = null
    }
    step()
  }

  /** Оборвать выезд скорости: `finish` — сразу поставить цель (пауза, перемотка), иначе скорость остаётся
   *  как есть (дальше её выставит `applySpeed` или новый трек). */
  private endGlide(finish: boolean) {
    const g = this.glide
    if (!g) return
    clearTimeout(g.timer)
    this.glide = null
    if (finish) g.el.playbackRate = g.to
  }

  /** Сыгранные по порядку (последний — текущий) — для короткой памяти последних треков. */
  private played: string[] = []

  /** Короткая память последних треков (docs/COMMUNITY.md Э8, `recent_cache.rs`): сообщить Rust очередь, позицию и
   *  сыгранные — он держит на диске текущий, 2 сыгранных до него и 2 следующих, остальное удаляет. */
  private keepRecent(ref: string) {
    if (this.privatePlayback) return
    if (this.played[this.played.length - 1] !== ref) this.played = [...this.played, ref].slice(-RECENT_HISTORY)
    // окно вокруг текущего, а не вся очередь: правилу кольца больше не нужно (`recent-window.ts`)
    const win = recentWindow(this.order.map((i) => this.tracks[i]?.ref ?? ''), this.pos, this.played)
    void api.recentKeep?.(win.queue, win.pos, this.played)?.catch(() => {})
  }

  /** `crossfade` — зовёт кроссфейд: старый дек ещё затухает, громкость нового выставит сам переход.
   *  `fallbackSkips` — сколько треков подряд уже пропущено из-за «нужен резервный сервис». */
  private async load(autoplay: boolean, startMs = 0, crossfade = false, fallbackSkips = 0, prepared?: { ref: string; stream: StreamUrl }, privacy = privateSession.mark()) {
    this.releaseRoomMix?.()
    this.leaveOffline(false)
    this.stopLyricLoop()
    if (this.installedBuildBlocked || !this.permits(this.current)) return
    if (this.current && !offline.allows(this.current)) return this.finishOffline()
    if (this.finishingEntry !== null) this.projectPlaylist()
    this.heardEntry = null
    if (!crossfade) {
      this.blend.abort()
      this.endFade()
      this.freshDeck(this.audio, 1)
    }
    this.leveler?.trackChanged()
    this.endGlide(false)
    if (isRoomContext(this.context)) tempo.enterRoom()
    else tempo.trackChanged(this.current?.ref ?? null)
    const a = this.audio
    const track = this.current
    if (!a || !track) return
    this.bindPrivacy(privacy)
    // до запроса потока: файл трека должен лечь уже в кольцо, а не мимо него
    this.keepRecent(track.ref)
    const token = ++this.loadToken
    this.forgetPendingLoad()
    const intent = this.pendingLoad = loadIntent(autoplay, startMs)
    this.rateSource = null
    this.ended = false
    this.error = null
    this.fallbackNeeded = false
    this.via = null
    this.explicitPreview = false
    this.source = null
    this.loading = true
    this.stage(0)
    this.durationMs = track.duration_ms
    this.place(startMs)
    this.hls?.destroy()
    this.hls = null
    this.quality = null
    this.streamInfo = null
    releaseMse(a) // старый MSE не должен привязать свой источник, пока ждем новую ссылку
    a.removeAttribute('src')
    this.updateMedia()
    // перенесённый трек без обложки и длительности — спросить сервис первым (NOW_ACCURACY_PROMPT §2)
    trackBackfill.enqueue([], track)

    action(`load ${token}`)
    try {
      const s = prepared?.ref === track.ref ? prepared.stream : await api.streamUrl(track.ref, track)
      if (token !== this.loadToken || !this.permits(track)) return action(`cancel ${token}`)
      this.stage(0.35)
      this.announce(s, track.ref)
      await this.attach(s, track.ref, token, intent)
      if (this.deniedYandexToken === token) return action(`preview ${token}`)
      if (token !== this.loadToken || this.pendingLoad !== intent) return action(`cancel ${token}`)
      action(`${s.kind === 'hls' ? 'hls' : 'file'} ${token}`)
      this.localMisses = 0
      removedTracks.mark(track.ref, false)
      this.saveState()
    } catch (e) {
      action(`${token !== this.loadToken ? "cancel" : "error"} ${token}`)
      // play() отклонён из-за ошибки потока — её уже подхватил onMediaError и ищет резервный сервис
      if (token !== this.loadToken || this.fallbackTried === token) return
      if (prepared) return this.onError(errorText(e))
      if (isFallbackError(track.ref, e) && this.skipFallback(intent.autoplay, fallbackSkips + 1)) return
      this.fallbackNeeded = isFallbackError(track.ref, e)
      if (isRemovedError(track.ref, rawError(e))) removedTracks.mark(track.ref, true)
      this.onError(errorText(e))
      // файл с компьютера пропал уже в очереди — дальше, а не стоп; круг без живых треков не крутим
      if (intent.autoplay && isLocalRef(track.ref) && ++this.localMisses < this.order.length) void this.next(false)
    } finally {
      if (this.pendingLoad === intent) this.pendingLoad = null
      intent.finish()
    }
  }

  /** Поток в дек: HLS — через hls.js, файл — в <audio>; потом скорость и старт (`autoplay`). */
  private async attach(s: StreamUrl, ref: string, token: number, intent: LoadIntent) {
    const a = this.audio
    if (!a) return
    // обработчики hls.js вешаются сразу после loadSource — события идут асинхронно, ничего не теряется
    if (rejectYandexPreview(ref, s, this.current?.duration_ms ?? 0, 0)) {
      // Explicit legacy response: no mount, no media request.
      this.rateSource = { el: a, ref }
      this.blockYandexPreview(a)
      return
    }
    const startMs = intent.startMs
    const hls = await mountStream(a, s, startMs / 1000, settings.get('audio.mse'))
    if (token !== this.loadToken || this.pendingLoad !== intent || !this.permits(this.current)) {
      hls?.destroy()
      return
    }
    hls?.on(Hls.Events.ERROR, (_e, data) => {
      if (data.fatal && token === this.loadToken && hls === this.hls) void this.onMediaError(`HLS: ${data.details}`)
    })
    hls?.on(Hls.Events.MANIFEST_PARSED, () => token === this.loadToken && this.loadProgress !== null && this.stage(0.6))
    hls?.on(Hls.Events.FRAG_LOADED, () => token === this.loadToken && this.loadProgress !== null && this.stage(0.9))
    this.hls = hls
    this.applySpeed()
    if (a === this.audio) {
      this.rateSource = { el: a, ref }
      if (this.blockYandexPreview(a)) return
      // MSE может сообщить длительность ещё внутри mountStream, пока источник не принят.
      if (a.readyState > 0 && Number.isFinite(a.duration) && a.duration > 0) this.updateDuration(a)
      // A new source owns the timeline now. Invalidate the previous source's monotonic floor;
      // keep the current intent (including an explicit seek during loading).
      this.place(intent.startMs)
    }
    this.listenedMs = 0
    this.startedAt = Date.now()
    this.lastTick = 0
    if (intent.startMs !== startMs) a.currentTime = intent.startMs / 1000
    if (intent.autoplay) {
      intent.issued = true
      const epoch = ++this.playEpoch
      const owns = () => this.playEpoch === epoch && token === this.loadToken && this.pendingLoad === intent && this.deniedYandexToken !== token && this.permits(this.current)
      try {
        if (nativeMacAudio) this.resumeContext()
        await playEl(a, owns)
      } catch (e) {
        if (owns()) throw e
      }
    }
    if (!intent.autoplay && token === this.loadToken && this.pendingLoad === intent) {
      this.loading = false
      this.stage(1)
    }
  }

  /** Трек, для которого всплывашку резерва уже показали, — второй раз на тот же трек молчим. */
  private fallbackShown: string | null = null

  /** Плашка качества и всплывашка «Играет из YouTube Music — в SoundCloud недоступен» (одна на трек, 4 с). */
  private announce(s: StreamUrl, ref: string) {
    this.explicitPreview = s.preview === true
    this.quality = s.quality
    this.streamInfo = { signal: s.signal, kind: s.kind, preview: s.preview }
    this.via = s.via
    this.source = s.source ?? null
    const notice = fallbackNotice(s.via, ref, this.fallbackShown)
    this.fallbackShown = notice.shown
    if (!notice.text || this.context === RECAP_CONTEXT) return
    const back = canReturn(s.via) ? { label: t('Вернуть'), run: () => this.returnOwn(ref) } : null
    toast.show(notice.text, FALLBACK_TOAST_MS, back)
  }

  /** «Вернуть» в тосте резерва: тот же трек снова со своего сервиса, с того же места. Новый запуск (`stream_url`, не
   *  `broken`) сам снимает замену после сбоя; свой поток снова не откроется — резерв по тем же правилам. */
  private returnOwn(ref: string) {
    if (this.current?.ref !== ref) return
    this.fallbackShown = null
    void this.load(!isRoomContext(this.context) && (this.playing || this.loading), this.positionMs)
  }

  /** Загрузка, для которой уже звали `stream_fallback`, и сколько раз: первый сбой ядро чинит свежей ссылкой своего
   *  потока, второй уводит в резерв (FIXES Э5в §3); третьего не ждём, показываем ошибку. */
  private fallbackTried = -1
  private fallbackCount = 0

  /** Свой поток открылся, но не играет (ошибка <audio> или hls.js) — тот же трек из резервного
   *  сервиса (`stream_fallback`), с того же места. Не нашёлся или резерв выключен — ошибка как раньше. */
  private async onMediaError(message: string, orNext = false) {
    if (this.deniedYandexToken === this.loadToken) return
    const track = this.current
    this.rateSource = null
    if (track && !offline.allows(track)) return this.finishOffline()
    if (!this.permits(track)) return this.pause()
    if (track && this.provisionalRef === track.ref) return this.onError(message)
    const token = this.loadToken
    const tries = this.fallbackTried === token ? this.fallbackCount : 0
    // Резерв мог открыться только со второй попытки. Поиск после ended ограничен отдельно в cutShortAtEnd.
    const canRetry = track && !isLocalRef(track.ref) && (orNext || tries < 2) && settings.get('audio.fallback')
    // `orNext` — отрывок дослушан до конца, а не сбой: замены нет — идём дальше, трек в ошибке не залипает
    if (!track || !canRetry) return orNext && track ? this.finishPreview() : this.onError(message)
    const endedRef = orNext ? (this.via?.ref ?? track.ref) : undefined
    this.blend.abort()
    this.fallbackTried = token
    this.fallbackCount = tries + 1
    // на конце потока <audio> уже на паузе (`playing` false), но слушали до этого — продолжаем играть
    const resume = !isRoomContext(this.context) && (this.pendingLoad?.autoplay ?? (orNext || this.playing || this.loading))
    ++this.playEpoch
    const intent = this.pendingLoad = loadIntent(resume, this.positionMs)
    this.loading = resume
    try {
      const s = await api.streamFallback(track.ref, track, endedRef)
      if (token !== this.loadToken || this.pendingLoad !== intent) return
      if (orNext && (s.preview || (s.via?.ref ?? track.ref) === endedRef || !settings.get('audio.fallback'))) {
        if (intent.autoplay) this.finishPreview()
        return
      }
      this.durationMs = track.duration_ms
      this.hls?.destroy()
      this.hls = null
      this.error = null
      this.announce(s, track.ref)
      await this.attach(s, track.ref, token, intent)
    } catch {
      if (token !== this.loadToken || this.pendingLoad !== intent) return
      if (orNext && intent.autoplay) this.finishPreview()
      else this.onError(message)
    } finally {
      if (this.pendingLoad === intent) this.pendingLoad = null
      intent.finish()
    }
  }

  /** Сколько пропавших файлов с компьютера подряд пропущено — чтобы не ходить по кругу. */
  private localMisses = 0

  /** Трек сам не играет (нужен резервный сервис) — не стоп, а следующий по очереди. Вся очередь
   *  такая — `false`: остаётся понятное состояние «нужен резервный сервис» в мини-плеере. */
  private skipFallback(autoplay: boolean, skips: number): boolean {
    if (!autoplay) return false
    const p = fallbackSkipPos(this.pos, this.order.length, this.repeat, skips)
    if (p === null) return false
    toast.show(t('Нужен резервный сервис, трек пропущен'))
    this.pos = p
    void this.load(true, 0, false, skips)
    return true
  }

  private onTime() {
    const a = this.audio!
    const ms = a.currentTime * 1000
    // считаем реально прослушанное: только маленькие шаги вперёд, без перемоток
    const delta = ms - this.lastTick
    if (this.playing && delta > 0 && delta < 2000) this.listenedMs += delta
    this.lastTick = ms
    this.positionMs = ms
    if (!this.repeatLyrics()) this.maybeCrossfade(a, ms)
  }

  /** Дек под новый трек: ручки сведения в покое (фильтр, эхо, сдвиг тона от оборванного перехода не
   *  достаются следующему треку), громкость `gain` сразу. */
  private freshDeck(el: HTMLAudioElement | null, gain: number) {
    const chain = el && this.chains.get(el)
    if (chain && this.ctx) restDeck(chain, this.ctx.sampleRate / 2, this.ctx.currentTime)
    this.gainTo(el, gain, 0)
  }

  /** Плавно (`sec`) выставить громкость дека в Web Audio; 0 с — сразу. */
  private gainTo(el: HTMLAudioElement | null, v: number, sec: number) {
    const g = el ? this.chains.get(el)?.gain : null
    if (!g || !this.ctx) return
    const t = this.ctx.currentTime
    g.gain.cancelScheduledValues(t)
    g.gain.setValueAtTime(g.gain.value, t)
    if (sec > 0) g.gain.linearRampToValueAtTime(v, t + sec)
    else g.gain.setValueAtTime(v, t)
  }

  /** Конец трека близко — кроссфейд (`audio.crossfade`, с) или бесшовная стыковка (`audio.gapless`).
   *  За 6 с до перехода поток следующего трека запрашивается заранее, чтобы старт был мгновенным. */
  private maybeCrossfade(a: HTMLAudioElement, ms: number) {
    if (this.offlineFade !== null || this.lyricLoop || this.crossing || this.loading || !this.playing || !this.ctx || this.repeatMode === 'one') return
    if (sleep.waitsFor(this.current?.ref)) return
    // До метаданных нельзя планировать по длине карточки. Отрывок слушаем до ended даже без резерва.
    const dur = this.deckDuration(a)
    if (streamExtent(this.current?.duration_ms ?? 0, dur, this.explicitPreview) !== 'full' || dur < 20_000) return
    const p = nextPos(this.pos, this.order.length, this.repeatMode, false)
    const next = p === null ? null : (this.tracks[this.order[p]] ?? null)
    if (this.finishingEntry !== null || !this.permits(next) || !this.permits(this.current)) return
    const blendOn = this.blendOn
    const chain = this.chains.get(a)
    const cur = this.current
    if (cur && chain) {
      const deckA = { el: a, chain, extent: () => {
        const durationMs = this.deckDuration(a, cur)
        return { state: streamExtent(cur.duration_ms, durationMs, this.explicitPreview), durationMs }
      } }
      const scope = this.blendPlanScope
      const c = { a: cur, b: next, deckA, posMs: ms, durMs: dur, enabled: blendOn,
        rateA: tempo.rate, linkedA: tempo.linked, manualScope: scope ?? undefined,
        manualGeneration: this.intentGeneration,
        manualCurrent: () => scope && this.audio === a && this.blendPlanScope === scope ? this.intentGeneration : null }
      if (this.blend.consider(c)) return
      // A still owns playback. A failed late start must use its single normal ended → next path, not load B again here.
      if (next && this.blend.needsStraightHandoff(cur.ref, next.ref)) return
    }
    const requested = this.overlapMs
    if (!requested || p === null || !next) return
    // Prefetch and gain automation are in wall time, even at a manual speed or during a return glide.
    const rate = a.playbackRate
    const heard = Number.isFinite(rate) && rate > 0 ? rate : 1
    // Как на телефонах, короткая запись не должна целиком уйти на кроссфейд.
    // До загрузки личной скорости B учитываем максимум 2×. Краевую тишину не считаем музыкой.
    const analysis = this.blendAnalysisOf(next.ref)
    const span = fallbackOverlapMs(requested, dur, heard, next.duration_ms, analysis)
    if (!span) return // очень короткая вставка переходит по штатному ended
    const left = (dur - ms) / heard
    if (left < span + 6000 && this.warmedFor !== next.ref) {
      this.warmedFor = next.ref
      void api.streamUrl(next.ref, next).catch(() => {})
    }
    // timeupdate идёт ~4 раза в секунду — запас на один шаг
    if (left <= span + 260) void this.crossfade(p, span)
  }

  /** Переход на следующий трек внахлёст: он стартует на втором деке с нуля громкости, громкости
   *  плавно меняются местами, старый дек останавливается. Для приложения это обычный «следующий». */
  private async crossfade(p: number, span: number) {
    if (!this.permits(this.tracks[this.order[p]]) || !this.permits(this.current)) return
    const old = this.audio
    const neu = this.decks.find((d) => d !== old)
    if (!old || !neu) return
    this.endFade()
    this.finishPlay(false)
    const oldHls = this.hls
    const fromId = this.entryIds[this.order[this.pos]]
    this.hls = null
    this.freshDeck(neu, 0)
    this.audio = neu
    this.pos = p
    const fade: Fade = { fromId, el: old, hls: oldHls, timer: null }
    this.fading = fade
    try {
      await this.load(true, 0, true)
      // Ошибка дека передает тот же B резервному источнику. Пока он готовится, A остается доступен.
      while (this.fading === fade && this.pendingLoad) await this.pendingLoad.done
    } catch (e) {
      if (this.fading === fade) this.endFade()
      throw e
    }
    if (this.fading !== fade) return // пауза, перемотка или новый источник уже отпустили A
    if (this.error || neu.paused) { this.endFade(); return }
    const sec = span / 1000
    this.gainTo(neu, 1, sec)
    this.gainTo(old, 0, sec)
    // оба дека звучат — выравниватель стоит, иначе хвост старого трека раздует громкость нового
    this.leveler?.hold(true)
    fade.timer = setTimeout(() => { if (this.fading === fade) this.endFade() }, span + 250)
  }

  /** Остановить затухающий дек (переход закончился или его прервали пауза, перемотка, другой трек). */
  private endFade() {
    const f = this.fading
    if (!f) return
    if (!this.blendHeld) this.leveler?.hold(false)
    this.fading = null
    if (f.timer !== null) clearTimeout(f.timer)
    f.el.pause()
    f.hls?.destroy()
    releaseMse(f.el)
    f.el.removeAttribute('src')
    f.el.load()
    this.gainTo(f.el, 0, 0)
    this.gainTo(this.audio, 1, 0)
  }

  /** Сведение довело B до «текущего» (§6.5): плеер принимает уже играющий дек без `load()` — без щелчка,
   *  без сброса позиции. Возвращает hls.js прежнего дека — его освободит контроллер вместе с деком. */
  private adoptDeck(el: HTMLAudioElement, hls: Hls | null, s: StreamUrl, track: Track, listenedMs: number, savedSound?: TrackSound | null, privacy: number | null = null): Hls | null {
    this.stopLyricLoop()
    this.finishPlay(false)
    const oldHls = this.hls
    this.audio = el
    this.rateSource = { el, ref: track.ref }
    this.hls = hls
    this.pos = this.posOf(track)
    this.heardEntry = this.entryIds[this.order[this.pos]] ?? null
    this.bindPrivacy(privacy)
    this.keepRecent(track.ref)
    ++this.loadToken
    this.forgetPendingLoad()
    this.leveler?.trackChanged()
    this.endGlide(false)
    tempo.trackChanged(track.ref, savedSound)
    this.ended = false
    this.error = null
    this.fallbackNeeded = false
    this.loading = false
    this.durationMs = this.deckDuration(el, track) || track.duration_ms
    this.announce(s, track.ref)
    this.listenedMs = listenedMs
    this.startedAt = Date.now() - listenedMs
    this.lastTick = el.currentTime * 1000
    this.place(this.lastTick)
    this.clock.play(el.currentTime, performance.now(), el.playbackRate)
    this.syncFrames()
    this.setPlaying(true)
    return oldHls
  }

  /** Где в порядке воспроизведения трек, который сведение сделало текущим (очередь могли поменять). */
  private posOf(track: Track): number {
    const p = nextPos(this.pos, this.order.length, this.repeatMode, false)
    if (p !== null && this.tracks[this.order[p]]?.ref === track.ref) return p
    const after = this.order.findIndex((i, k) => k > this.pos && this.tracks[i]?.ref === track.ref)
    return after >= 0 ? after : (p ?? this.pos)
  }

  private onEnded() {
    // Конец старого декодера может уже стоять в очереди событий при передаче клипу (или смене src).
    // Очередь продвигает только настоящий конец текущего источника.
    if (this.deniedYandexToken === this.loadToken || !this.audio?.ended || this.mediaPlayingHook?.() != null) return
    if (this.current && !offline.allows(this.current)) return this.finishOffline()
    if (this.pendingLoad && !this.pendingLoad.issued) return
    if (sleep.finishAtEnd(this.current?.ref)) return
    if (this.finishingEntry === null && (this.repeatLyrics() || this.cutShortAtEnd())) return
    void this.next(false)
  }

  private finishPreview() {
    toast.show(t('Только отрывок'))
    void this.next(false)
  }

  /** Продолжить A с места обрыва один раз за загрузку. Это не обычный повтор сбойной ссылки. */
  private cutShortAtEnd(): boolean {
    const track = this.current
    const a = this.audio
    if (!track || !a || isLocalRef(track.ref) || this.crossing || this.blend.started()) return false
    const endMs = a.currentTime > 0 ? a.currentTime * 1000 : this.positionMs
    if (!this.explicitPreview && !isCutShort(track.duration_ms, endMs)) return false
    if (!settings.get('audio.fallback') || this.truncatedTried === this.loadToken) {
      this.finishPreview()
      return true
    }
    this.truncatedTried = this.loadToken
    this.positionMs = endMs
    void this.onMediaError(t('Только отрывок'), true)
    return true
  }

  private onError(message: string) {
    this.rateSource = null
    this.loading = false
    if (this.loadDone) clearTimeout(this.loadDone)
    this.loadProgress = null
    this.error = message
    this.playing = false
    this.playbackTimers(false)
    this.updateMedia()
  }

  /** Позиция таймлайна (мс) на кадр `ts`: плавно между timeupdate, монотонно, в пределах трека. */
  frameMs(ts = performance.now()): number {
    const ms = this.clock.read(ts) * 1000
    const max = this.durationMs || this.current?.duration_ms || 0
    return max ? Math.min(ms, max) : ms
  }

  /** Полосы прогресса (мини-плеер, ползунок): `fn` получает позицию каждый кадр, пока играет, и
   *  один раз на паузе, перемотке, смене трека. Пишет прямо в DOM — плеер не перерисовывается.
   *  `positionMs` (подписи времени) по-прежнему обновляется по timeupdate. */
  onFrame(fn: (ms: number) => void): () => void {
    this.frameSubs.add(fn)
    fn(this.frameMs())
    this.syncFrames()
    return () => this.frameSubs.delete(fn)
  }

  /** Жёстко поставить позицию: перемотка, смена трека, восстановление сессии. */
  private place(ms: number) {
    this.positionMs = ms
    this.clock.seek(ms / 1000)
    this.syncFrames()
  }

  /** Отдать подписчикам текущую позицию и запустить кадры, если часы идут. */
  private syncFrames() {
    const v = this.frameMs()
    for (const fn of this.frameSubs) fn(v)
    if (!this.raf && (this.frameSubs.size || this.lyricLoop) && this.clock.mode === 'running') this.raf = requestAnimationFrame(this.frame)
  }

  private frame = (ts: number) => {
    if ((!this.frameSubs.size && !this.lyricLoop) || this.clock.mode !== 'running') {
      this.raf = 0
      return
    }
    if (!this.repeatLyrics()) {
      const v = this.frameMs(ts)
      for (const fn of this.frameSubs) fn(v)
    }
    this.raf = requestAnimationFrame(this.frame)
  }

  private setPlaying(on: boolean) {
    this.playing = on
    if (on) this.ended = false
    if (on) this.resumeContext()
    if (on) this.error = null
    this.playbackTimers(on)
    this.saveState()
    this.updateMedia()
  }

  private playbackTimers(on: boolean) {
    if (this.heartbeat) clearInterval(this.heartbeat)
    this.heartbeat = on ? setInterval(() => this.saveState(), HEARTBEAT_MS) : null
    // позиция в снимок — чаще, чем сетевое состояние (`player_state`): отдельный таймер
    if (this.snapTimer) clearInterval(this.snapTimer)
    this.snapTimer = on ? setInterval(() => this.snap.schedule(), SNAPSHOT_INTERVAL_MS) : null
  }

  /** Засчитать прослушивание текущего трека, если дослушали достаточно (SPEC §3.8). */
  private finishPlay(skipped = false) {
    const t = this.current
    if (!t || !this.startedAt) return
    const listened = Math.round(this.listenedMs)
    for (const cb of this.durationHooks) cb(listened)
    if (!privateSession.publicSince(this.playPrivacy)) {
      this.startedAt = this.listenedMs = 0
      return
    }
    // Конец отрывка и Next после ошибки не выражают предпочтение. История прослушивания остаётся отдельной.
    const a = this.audio
    const technical = this.error !== null || (this.pendingLoad !== null && this.fallbackTried === this.loadToken)
      || streamExtent(t.duration_ms, (a?.duration ?? 0) * 1000, this.explicitPreview) === 'preview'
      || (!!a?.ended && isCutShort(t.duration_ms, a.currentTime > 0 ? a.currentTime * 1000 : this.positionMs))
    for (const cb of this.endHooks) cb(t, listened, skipped, technical)
    // прослушивание трека итогов в статистику не пишем — иначе итоги накручивают сами себя
    if (this.context !== RECAP_CONTEXT && countsAsPlay(listened, t.duration_ms) &&
      this.snapAccount && this.snapScope && this.sameSession(this.snapAccount, this.snapScope)) {
      // При передаче между деками Web Audio даёт дробные миллисекунды.
      // Сохраняем точность часов до отправки, обе метки Play у хранилища целочисленные.
      void api
        .recordPlay({ ref: t.ref, artist: t.artist, context: this.context, played_at: Math.round(this.startedAt), listened_ms: listened }, this.snapAccount, this.snapScope)
        .catch(() => {})
    }
    this.startedAt = 0
    this.listenedMs = 0
  }

  private state(): PlayerState {
    return {
      device_id: null,
      ref: this.current?.ref ?? null,
      context: this.context,
      is_playing: this.playing,
      position_ms: Math.round(this.positionMs),
      // в базе очередь — в исходном порядке; порядок перемешивания живёт только в памяти
      queue: this.tracks.map((t) => t.ref),
      queue_index: this.order[this.pos] ?? null,
      shuffle: this.shuffle,
      repeat: this.repeat,
      client_ts: Date.now(),
    }
  }

  private saveState() {
    // Выключение режима не превращает предыдущий трек в публичное продолжение.
    if (this.privateQueue) return
    // очередь итогов не сохраняем: закрыли приложение посреди итогов — вернётся то, что играло до них
    if (this.provisionalRef || !this.current || this.context === RECAP_CONTEXT || isRoomContext(this.context)) return
    this.snap.schedule()
    if (this.restoredUntouched) return // восстановленное состояние на сервер не шлём, пока пользователь ничего не сделал
    const owner = this.snapAccount, scope = this.snapScope
    if (!owner || !scope || !this.sameSession(owner, scope)) return
    // Один IPC сохраняет позицию и связанный с ней порядок под одним поколением.
    const order = queueExtra(this.order, this.autoRefs, this.tracks, this.autoIndices, this.manualIndices)
    const extra = JSON.stringify(order)
    const changed = extra !== this.lastExtra
    this.lastExtra = extra
    void api.savePlayerState(this.state(), this.durationMs, owner, scope, changed ? order : undefined).catch(() => {
      if (changed && this.sameSession(owner, scope) && this.lastExtra === extra) this.lastExtra = ''
    })
  }

  private lastExtra = ''

  /** Первое действие пользователя после восстановления (play, смена трека, правка очереди, seek): дальше состояние
   *  уходит на сервер как обычно. */
  intentGeneration = 0
  /** Сам переход трека и фоновая догрузка не отменяют явный запрос на новую рекомендацию. */
  recommendationIntentGeneration = 0
  private touch(user = true) {
    this.intentGeneration++
    if (user) this.recommendationIntentGeneration++
    this.restoredUntouched = false
  }

  /** Свежие обложка и длительность (у перенесённых треков их нет) — в очередь; у текущего ещё карточка в
   *  медиа-сессии и состояние на сервер сразу, не дожидаясь следующего сохранения. */
  private applyBackfill(fresh: readonly Track[]) {
    const byRef = new Map(fresh.map((f) => [f.ref, f]))
    const next = this.tracks.map((tr) => {
      const f = byRef.get(tr.ref)
      return f ? mergeMissing(tr, f) : tr
    })
    if (!next.some((tr, i) => tr !== this.tracks[i])) return
    const before = this.current
    this.tracks = next
    const f = before && byRef.get(before.ref)
    if (!before || !f || mergeMissing(before, f) === before) return
    if (!(this.durationMs > 0) && f.duration_ms > 0) this.durationMs = f.duration_ms
    this.updateMedia()
    this.saveState()
  }

  private updateMedia() {
    const t = this.current
    void api
      .mediaUpdate(
        t
          ? {
              active: true,
              track_ref: t.ref,
              artist_avatar: t.artists?.[0]?.avatar_url ?? null,
              title: t.title,
              artist: t.artist,
              album: t.album?.title,
              cover_url: t.cover_url,
              duration_ms: Math.round(this.durationMs),
              playing: this.mediaPlayingHook?.() ?? this.playing,
              position_ms: Math.round(this.positionMs),
              rate: this.audio?.playbackRate ?? 1,
            }
          : { active: false, playing: false },
        this.privatePlayback,
      )
      .catch(() => {})
  }

  // ——— снимок очереди и аккаунт ———

  private onVisibility = () => {
    if (document.visibilityState === 'hidden') this.snap.schedule()
    else if (this.playing && nativeMacAudio) this.resumeContext()
  }
  private onPageHide = () => this.snap.schedule()

  /** Тело снимка из текущего состояния; итоги и пустой плеер не пишем (как `saveState`). */
  private snapshotBody(acc: string, seq: number): SnapshotBody | null {
    if (this.privateQueue) return null
    if (settings.get('general.restore') === 'none') return null // «При запуске: ничего» — снимков не ведём
    if (isRoomContext(this.context)) {
      // Отложенная запись может начаться уже после смены контекста. Общий трек не подменяет личный снимок.
      const saved = this.beforeRoom
      if (!saved || saved.snap.hiddenQueue || saved.session !== account.sessionGeneration) return null
      return buildSnapshot({ ...saved.snap, account: acc, seq, savedAt: Date.now(), shuffle: saved.shuffle, repeat: saved.repeat })
    }
    if (this.provisionalRef || !this.current || this.context === RECAP_CONTEXT) return null
    const q = this.projection.complete(this.queueSlice())
    return buildSnapshot({
      account: acc,
      seq,
      savedAt: Date.now(),
      tracks: q.tracks,
      order: q.order,
      pos: q.pos,
      positionMs: this.positionMs,
      shuffle: this.shuffle,
      repeat: this.repeat,
      context: this.context,
      contextTitle: this.contextTitle,
      autoRefs: this.autoRefs,
      autoIndices: q.autoIndices,
      manualIndices: q.manualIndices,
      pinnedIndices: this.pinIndices(q),
    })
  }

  /** Чей аккаунт сейчас: id пользователя, без входа — 'local'; пока статус не пришёл или вошли, а `/me` ещё нет — null. */
  private accountKey(): string | null {
    return accountKeyOf({ user: account.user, signedIn: account.signedIn, checked: account.checked })
  }

  private waitAccountKey(): Promise<string> {
    const key = this.accountKey()
    if (key) return Promise.resolve(key)
    return new Promise((resolve) => this.keyWaiters.push(resolve))
  }

  private onAccountKey(key: string | null, scope: string | undefined) {
    if (scope !== this.snapScope) {
      void this.snap.stop()
      this.snapScope = scope
      this.lastExtra = ''
    } else if (key === this.snapAccount) return
    if (!key) return
    const waiters = this.keyWaiters
    this.keyWaiters = []
    for (const resolve of waiters) resolve(key)
    const change = accountChange(this.snapAccount, key)
    if (change === 'adopt' && this.initialQueue) return
    if (change === 'reset') this.leaveAccount(key)
    else {
      // Вход из локальной очереди сохраняет музыку. При новой сессии того же id
      // нужна новая последовательность номеров, старое чтение не подтверждаем.
      void this.snap.stop()
      this.snapAccount = key
      if (scope) void this.resumeWriter(key, scope)
    }
  }

  private async storedSeq(acc: string, scope: string): Promise<number | null> {
    const load = await api.playerSnapshotLoad(acc, scope)
    if (this.sameSession(acc, scope)) await api.playerSnapshotRestored(acc, scope)
    return load?.cur_seq ?? null
  }

  private async resumeWriter(acc: string, scope: string) {
    let seq: number | null = null
    try {
      seq = await this.storedSeq(acc, scope)
    } catch (e) {
      if (this.sameSession(acc, scope)) console.warn('номер снимка не прочитан', e)
    }
    if (!this.sameSession(acc, scope)) return
    this.snap.start(seq)
    this.snap.schedule()
  }

  /** Вышли или вошёл другой пользователь: стоп, очередь из памяти — прочь, под новым аккаунтом ничего не пишем.
   *  Rust очищает снимки под той же блокировкой, под которой проверяет поколение при записи. */
  private leaveAccount(next: string) {
    void this.snap.stop()
    if (this.snapTimer) clearInterval(this.snapTimer)
    this.snapTimer = null
    this.snapAccount = next
    this.roomEpoch++
    this.roomRate = this.roomBaseRate = null
    this.repeat = 'off'
    this.shuffle = false
    tempo.leaveAccount()
    this.beforeRoom = null
    this.resetQueueAudio()
    if (this.snapScope) void this.resumeWriter(next, this.snapScope)
  }

  private resetQueueAudio() {
    this.releaseRoomMix?.()
    ++this.playlistEpoch
    ++this.playlistRequest
    this.playlistRanks = new Map()
    this.playlistRevisions.clear()
    this.accessPending = null
    this.projection.reset()
    this.heardEntry = this.finishingEntry = null
    this.stopLyricLoop()
    this.fixedTempo = null
    this.blend.abort()
    this.endFade()
    this.endGlide(false)
    this.loadToken++
    this.forgetPendingLoad()
    this.rateSource = null
    this.hls?.destroy()
    this.hls = null
    for (const d of this.decks) {
      d.pause()
      releaseMse(d)
      d.removeAttribute('src')
      d.load()
    }
    this.startedAt = 0
    this.listenedMs = 0
    this.tracks = []
    this.order = []
    this.entryIds = []
    this.pinnedIds = new Set()
    this.hiddenQueue = false
    this.pos = 0
    this.autoIndices = new Set()
    this.manualIndices = new Set()
    this.context = null
    this.contextTitle = null
    this.via = null
    this.source = null
    this.quality = null
    this.streamInfo = null
    this.explicitPreview = false
    this.lastExtra = ''
    this.positionMs = 0
    this.durationMs = 0
    this.loading = false
    this.loadProgress = null
    this.error = null
    this.ended = false
    this.restoredUntouched = false
    this.setPlaying(false)
  }

  /** Настройки и последнее состояние: тот же трек и позиция, на паузе (`general.restore`). Очередь — из локального
   *  снимка аккаунта (`snapshot.ts`); старое `player_state` — только при первом запуске после обновления. */
  private async restore() {
    let key: string | null = null
    let scope: string | undefined
    let startedEarly = false
    let lastSeq: number | null = null
    try {
      const [volume, , baseMode, output, beforeMute] = await Promise.all([
        api.getSetting<number>('player.volume'),
        tempo.load(),
        api.getSetting<RestoreMode>('general.restore'),
        api.getSetting<string>('audio.output_device'),
        nativeMacAudio ? api.getSetting<number>('system.volume_before_mute').catch(() => null) : null,
      ])
      if (volume === 0 && typeof beforeMute === 'number' && beforeMute > 0 && beforeMute <= 1) this.beforeMute = beforeMute
      if (output && this.output.revision === 0) void this.output.choose(output)
      if (!settings.hasProfileOverride('player.volume') && typeof volume === 'number' && Number.isFinite(volume)) this.volume = Math.min(1, Math.max(0, volume))
      this.applyVolume()
      this.applySpeed()
      key = await this.waitAccountKey()
      let proved = true
      if (this.startupProfile) {
        let timeout: ReturnType<typeof setTimeout> | undefined
        try {
          await Promise.race([this.startupProfile, new Promise<boolean>(resolve => {
            timeout = setTimeout(() => resolve(false), 1200)
          })])
          proved = settings.hasVerifiedProfileScope()
        } finally { clearTimeout(timeout) }
      }
      if (key !== this.accountKey()) return // do not restore or mutate a previous account's snapshot
      const { mode, clearSnapshot } = profileRestoreMode(baseMode, settings.hasProfileOverride('general.restore')
        ? settings.get('general.restore') : undefined, proved)
      this.snapAccount = key
      scope = this.snapScope = settings.verifiedProfileStamp()
      if (!scope) return
      // что-то уже запустили, пока ждали аккаунт — не перебиваем
      startedEarly = !!this.current
      if (mode === 'none') {
        if (clearSnapshot) await api.playerSnapshotClear(key, scope) // только обычное подтверждённое «Ничего», не локальный импорт
        return
      }
      if (startedEarly) {
        lastSeq = await this.storedSeq(key, scope)
        return
      }
      const load = await api.playerSnapshotLoad(key, scope)
      if (!this.sameSession(key, scope)) return
      lastSeq = load?.cur_seq ?? null
      const picked = pickSnapshot(load, key)
      if (picked.clear) {
        lastSeq = null
        if (proved) await api.playerSnapshotClear(key, scope)
        return
      }
      if (!this.sameSession(key, scope)) return
      // пользователь успел запустить своё, пока читали, — не перебиваем, но попытка всё равно дошла до конца
      if (!this.current) {
        if (picked.snapshot) await this.applySnapshot(picked.snapshot, mode)
        else if (useLegacyRestore(load, legacyDone())) await this.applyLegacy(mode, key)
      }
      if (load && this.sameSession(key, scope)) await api.playerSnapshotRestored(key, scope)
    } catch {
      // вне приложения (npm run dev) — просто пустой плеер; сбой посреди восстановления счётчик попыток не сбрасывает
    } finally {
      if (key !== null && scope && this.sameSession(key, scope)) {
        markLegacyDone()
        this.snap.start(lastSeq)
        if (startedEarly) this.snap.schedule()
      }
    }
  }

  get queueShelf() {
    if (!settings.verifiedProfileStamp() || this.privateQueue || isRoomContext(this.context) ||
        isPartyContext(this.context) || this.context === RECAP_CONTEXT || this.fixedTempoActive) return null
    return queueOwner(account.server, this.accountKey())
  }

  async remember(name: string) {
    const owner = this.queueShelf, key = this.accountKey()
    const snap = this.snapshotQueue()
    if (!owner || !key || !snap || snap.hiddenQueue || snap.hiddenTrack || this.provisionalRef) return false
    const body = buildSnapshot({ ...snap, account: key, seq: 0, savedAt: Date.now(),
      repeat: this.repeat, shuffle: this.shuffle }, true)
    if (!body) return false
    await rememberQueue(owner, name, body)
    return owner === this.queueShelf
  }

  async recall(name: string) {
    const owner = this.queueShelf, key = this.accountKey()
    if (!owner || !key) return false
    const session = account.sessionGeneration, intent = this.intentGeneration
    const request = ++this.playlistRequest, scope = settings.verifiedProfileStamp()
    const valid = () => owner === this.queueShelf && session === account.sessionGeneration &&
      request === this.playlistRequest && intent === this.intentGeneration &&
      scope === settings.verifiedProfileStamp() && !this.transitioning && !this.provisionalRef
    const body = await recallQueue(owner, name, key)
    if (!body || !valid() || isRoomContext(body.context) || isPartyContext(body.context) ||
      body.context === RECAP_CONTEXT) return false
    return !!await this.applySnapshot(body, 'queue', valid)
  }

  /** Поднять очередь из снимка на паузе: недоступный текущий — ближайший доступный, остальная очередь цела. */
  private async applySnapshot(body: SnapshotBody, mode: RestoreMode | null | undefined, replace?: () => boolean) {
    const scope = this.snapScope
    // в офлайне играет только то, что есть на диске (зеркало `offline` ещё может не прогрузиться)
    const offRefs = (await api.offlineState()) ? new Set(await api.offlineRefs()) : null
    const ready = replace ?? (() => !this.current && this.sameSession(body.account, scope))
    if (!ready()) return
    const { order, pos } = orderOf(body)
    const playable = (t: Track) => (offRefs ? offRefs.has(t.ref) : t.available !== false)
    const saved = body.auto_indices ?? [...uniqueAutoIndices(body.tracks.map(t => t.ref), body.auto ?? [])]
    const rows = restoreOrigins(body.tracks, body.context, body.playlist_entries, new Set(body.manual_indices), new Set(saved))
    const limited = rows.some(sourceOf) && myQuotasOn()
    if (limited && (!await this.readRanks(rows) || !ready())) return
    const available = (row: Track) => playable(row) && !removedTracks.refs.has(row.ref) && this.permits(row)
    if (replace && !rows.some(available)) return
    const q = restorableQueue(rows, order, pos, !!offRefs, replace && !offRefs ? available : playable)
    if (!q) return
    if (replace) {
      // Только после всех проверок завершаем реальное прослушивание. Новому
      // вхождению до нажатия Play не назначаем время старта и не монтируем поток.
      const ranks = this.playlistRanks
      this.touch()
      this.finishPlay()
      this.resetQueueAudio()
      this.playlistRanks = ranks
    }
    // «При запуске: трек» — только сам трек, без очереди
    const only = mode === 'track'
    this.tracks = only ? [q.tracks[q.order[q.pos]]] : q.tracks
    this.entryIds = this.freshIds(this.tracks.length)
    this.hiddenQueue = false
    this.order = only ? [0] : q.order
    this.pos = only ? 0 : q.pos
    this.bindPrivacy(privateSession.mark())
    this.context = body.context
    this.contextTitle = body.context_title
    this.repeat = body.repeat
    this.shuffle = body.shuffle
    // parseSnapshot создаёт отдельный объект для каждого вхождения. В офлайне часть строк отфильтрована.
    const restoreMarks = (indices: number[]) => {
      if (only || !indices.length) return new Set<number>()
      const marked = new Set(indices.map(i => rows[i]))
      return new Set(q.tracks.flatMap((t, i) => marked.has(t) ? [i] : []))
    }
    this.autoIndices = restoreMarks(saved)
    this.manualIndices = restoreMarks(body.manual_indices ?? [])
    this.pinnedIds = new Set([...restoreMarks(body.pinned_indices ?? [])].map(i => this.entryIds[i]))
    this.restoredUntouched = true
    const removed = limited && this.tracks.some(row => !this.permits(row, true)) && this.projectPlaylist()
    if (!this.current) return
    this.lastExtra = JSON.stringify(queueExtra(this.order, this.autoRefs, this.tracks, this.autoIndices, this.manualIndices))
    this.durationMs = this.tracks[this.order[this.pos]]?.duration_ms ?? 0
    this.place(q.moved || removed ? 0 : body.position_ms)
    this.updateMedia()
    trackBackfill.enqueue([], this.current)
    if (replace) this.snap.schedule()
    return true
  }

  /** Первый запуск после обновления (снимков ещё не было): прежний путь через `player_state` и `queue_extra`. */
  private async applyLegacy(mode: RestoreMode | null | undefined, account: string) {
    const scope = this.snapScope
    const saved = await api.loadPlayerState(account, scope)
    const extra = saved?.extra ?? null
    if (!saved || !saved.tracks.length || this.current || !this.sameSession(account, scope)) return
    const { state } = saved
    const offRefs = (await api.offlineState()) ? new Set(await api.offlineRefs()) : null
    // Пользователь мог выбрать трек или сменить аккаунт, пока читали офлайн-кэш.
    if (this.current || !this.sameSession(account, scope)) return
    const refs = state.queue.map(ref => ({ ref }))
    const origins = validOrigins(extra?.playlist_entries, refs) ? extra.playlist_entries : undefined
    const byIndex = new Map(origins?.map(([i, ref, playlist, item, original]) => [i, { playlist, item, original: original ?? ref }]))
    const aligned: SavedOrigin[] = []
    let cursor = 0
    for (let i = 0; i < refs.length; i++) {
      if (saved.tracks[cursor]?.ref !== refs[i].ref) continue
      const source = byIndex.get(i)
      if (source) aligned.push([cursor, refs[i].ref, source.playlist, source.item, source.original])
      cursor++
    }
    const markers = restoreQueue(saved.tracks, state.queue, state.queue_index, false, extra)
    const rows = restoreOrigins(saved.tracks, state.context, origins ? aligned : undefined,
      markers.manualIndices, markers.autoIndices)
    const limited = rows.some(sourceOf) && myQuotasOn()
    if (limited && (!await this.readRanks(rows) || this.current || !this.sameSession(account, scope))) return
    let tracks = offRefs ? rows.filter((t) => offRefs.has(t.ref)) : rows
    if (mode === 'track') tracks = tracks.filter((t) => t.ref === state.ref).slice(0, 1)
    if (!tracks.length) return
    const found = tracks.findIndex((t) => t.ref === state.ref)
    this.tracks = tracks
    this.pinnedIds = new Set()
    this.entryIds = this.freshIds(tracks.length)
    this.hiddenQueue = false
    this.bindPrivacy(privateSession.mark())
    this.context = state.context
    this.repeat = state.repeat
    this.shuffle = state.shuffle
    const q = restoreQueue(tracks, state.queue, state.queue_index, state.shuffle, mode === 'track' ? null : extra)
    this.order = q.order
    this.pos = q.pos
    this.autoIndices = q.autoIndices
    this.manualIndices = q.manualIndices
    this.restoredUntouched = true
    const removed = limited && tracks.some(row => !this.permits(row, true)) && this.projectPlaylist()
    if (!this.current) return
    this.lastExtra = JSON.stringify(queueExtra(this.order, this.autoRefs, this.tracks, this.autoIndices, this.manualIndices))
    this.durationMs = this.tracks[this.order[this.pos]].duration_ms
    this.place(found >= 0 && !removed ? state.position_ms : 0)
    this.updateMedia()
    trackBackfill.enqueue([], this.current)
  }
}

export const player = new Player()

export function formatTime(ms: number): string {
  const s = Math.max(0, Math.floor(ms / 1000))
  const h = Math.floor(s / 3600)
  const m = Math.floor((s % 3600) / 60)
  const sec = String(s % 60).padStart(2, '0')
  return h ? `${h}:${String(m).padStart(2, '0')}:${sec}` : `${m}:${sec}`
}

// Vite HMR: модуль плеера подменили — старый экземпляр глушим, новый поднимет App.
if (import.meta.hot) {
  import.meta.hot.dispose(() => player.destroy())
}
