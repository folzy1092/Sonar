// Sonar Mix (SPEC §3.7): порции по 10 треков от Rust (`wave_portion`), сессия — здесь:
// что уже выдано, какие артисты на паузе (два пропуска подряд), догрузка, когда очередь кончается.
// Сигналы — оценка исхода трека (`reward.ts`, docs/WAVE.md 1.3): ручной пропуск с минусом пишется в
// `skips`, два ранних пропуска артиста подряд — пауза, оценка ≥ +1 — «зашло»; 👎 — трек больше не
// попадёт в волну, текущий — сразу дальше. Артист везде — главный (`artistKey`, как в Rust).
// Волна учится на ходу (как у Яндекса): дослушанные и лайкнутые в этой сессии треки становятся
// сидами следующих порций, однократно пропущенные артисты теряют вес, теги пропущенных треков
// идут в минус (теги зашедших — в плюс), частые артисты сессии уступают место другим; один исполнитель (в том числе
// фитом или в названии перезалива) — не больше двух раз на 10 треков (Rust, по порядку `served`). Стиль сессии (режим и «волна по треку») держится, пока волна играет —
// перемотка меняет трек, а не стиль. Два ранних пропуска подряд (`skip-series.ts`) пересобирают
// «Далее»: ещё не игравшие треки волны уходят, кроме ближайшего, и тут же приходит новая порция.
import { serviceOf, type ServiceId } from '../lib/services'
import { trackKeys } from '../lib/artist-prefs-core'
import { untrack } from 'svelte'
import { api, errorText, type Track } from '../lib/api'
import { firstArtists } from '../lib/first-artists.svelte'
import { account } from '../lib/account.svelte'
import { captureLibraryScope, onLibraryScopeChange } from '../lib/library-scope'
import { toast } from '../lib/toast.svelte'
import { player } from './player.svelte'
import { settings } from '../lib/settings.svelte'
import { library } from '../lib/library.svelte'
import { t } from '../lib/i18n.svelte'
import { artistKey, reward } from './reward'
import { freshShort } from '../lib/wave-why'
import { SkipSeries } from './skip-series'
import { offline } from '../lib/offline.svelte'
import { RECAP_CONTEXT } from '../lib/recap-music'
import { isRoomContext } from '../lib/rooms/room-context'
import { dayKey } from '../lib/telemetry'
import { telemetry } from '../lib/telemetry.svelte'
import { privateSession } from '../lib/private-session.svelte'
import { WAVE_FILTER_EMPTY, WAVE_PROVIDER_UNAVAILABLE, waveChoices, waveShortageFromError, waveShortageFromTracks, type WaveShortage } from '../lib/wave-controls'
import { cancelRecommendationStart, recommendationStartPending, startRecommendation } from './recommendation-start'

export const WAVE_CONTEXT = 'wave'

/** Настроения Sonar Mix — чипы под «Sonar Mix» на главной (клик по кнопке — следующее). Настроение Rust
 *  угадывает по жанру, тегам и названию (wave.rs `mood_fit`) и учится у тебя (профиль тегов режима);
 *  «Популярное» ещё тянет треки с большим числом прослушиваний. Во всех настроениях учитывается время суток.
 *  Старое «Незнакомое» (`new`) убрано — сохранённое значение читается как «Обычное» (`settings.svelte.ts`). */
export const WAVE_MODES = [
  { id: 'own', title: 'настроение::Обычное', sub: 'по твоим лайкам', icon: 'heart' },
  { id: 'fun', title: 'Весёлое', sub: 'поп, хаус, движ', icon: 'sun' },
  { id: 'calm', title: 'Спокойное', sub: 'чилл, лоу-фай, акустика', icon: 'headphones' },
  { id: 'sad', title: 'Грустное', sub: 'когда накрыло', icon: 'cloudDown' },
  { id: 'hard', title: 'Жёсткое', sub: 'фонк, рэйдж, рок', icon: 'bolt' },
  { id: 'night', title: 'Ночное', sub: 'синтвейв, трип-хоп, дип-хаус', icon: 'moon' },
  { id: 'sleep', title: 'Сон', sub: 'эмбиент, тихо, без слов', icon: 'eyeClosed' },
  { id: 'popular', title: 'Популярное', sub: 'хиты и тренды', icon: 'trending' },
  { id: 'focus', title: 'Концентрация', sub: 'инструментал, лоу-фай, классика', icon: 'headphones' },
  // «Свежее» (docs/PACK_2.md §4): релизы за 30 дней, которых нет в твоих прослушиваниях (wave.rs `fresh_pool`)
  { id: 'fresh', title: 'Новые релизы', sub: 'релизы за месяц, которых ты не слышал', icon: 'fresh' },
] as const
export type WaveMode = (typeof WAVE_MODES)[number]['id']

/** Режим, часовой пояс и сессия — в каждый запрос порции (сессия нужна журналу `wave_events`). */
const preferences = () => waveChoices(settings.get('wave.discovery'), settings.get('wave.track_language'), settings.get('wave.genre'))
function ctx(sid: string) {
  return { mode: settings.get('wave.mode'), starter_artists: firstArtists.selected, ...preferences(), tz_min: new Date().getTimezoneOffset(), session_id: privateSession.active ? undefined : sid }
}
const waveErrorText = (error: unknown) => {
  const reason = waveShortageFromError(error)
  return reason === 'matches' ? t(WAVE_FILTER_EMPTY) : reason === 'provider' ? t(WAVE_PROVIDER_UNAVAILABLE) : errorText(error)
}

/** Id сессии волны. `crypto.randomUUID` есть только в безопасном контексте — на всякий случай запасной путь. */
const newSessionId = () =>
  typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function'
    ? crypto.randomUUID()
    : `${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 10)}`
/** Догружать, когда до конца очереди осталось столько треков. */
const PREFETCH_LEFT = 3
/** «Волна офлайн»: сколько следующих треков держать скачанными. */
const OFFLINE_AHEAD = 15
/** Сколько последних «хороших» треков сессии отправлять сидами. */
const SESSION_SEEDS = 4
/** Сколько последних пропущенных треков сессии отправлять — их теги идут в минус. */
const SESSION_BAD = 6
/** Передаем столько же позиций, сколько Rust берет для окна повторов из 10 треков. */
const REPEAT_HISTORY = 9
/** Сколько раз подряд старт Sonar Mix перезапускается из-за смены настроек во время загрузки (как MAX_RESTARTS на Android). */
const MAX_START_RESTARTS = 3

const normalized = (name: string) => name.normalize('NFKC').trim().toLowerCase().replace(/[\s\p{P}]+/gu, ' ').trim()
function credits(track: Track) {
  const names = trackKeys(track)
  // Явный фит иногда есть лишь в названии перезалива.
  for (const text of [track.title, track.artist]) {
    const guest = text?.match(/(?:\s|\(|\[)(?:feat\.?|ft\.?|featuring|при участии)\s+([^()[\]]+)/iu)
    if (guest) names.push(...guest[1].split(/[,;&]/))
  }
  return names.map(normalized).filter(Boolean)
}

class Wave {
  source = $state<ServiceId | null>(null)
  discoveryShort = $state(false)
  private less = new Map<string, string>()
  private sourceRevision = $state(0)
  private eligible(track: Track, session: boolean) {
    if (track.available === false || this.disliked.has(track.ref) || (this.source && serviceOf(track.ref) !== this.source)) return false
    const names = credits(track)
    if (session && (names.some(name => this.less.has(name)) || this.paused.has(artistKey(track)))) return false
    return !Object.entries(settings.get('wave.artist_prefs') ?? {}).some(([name, pref]) =>
      pref.level === 'never' && names.includes(normalized(name)))
  }

  setSource(next: ServiceId | null) {
    if (this.source === next) return
    this.source = next
    this.sourceRevision++
    this.preview = []
    this.observedOptions = this.preferencesKey()
    this.shortage = this.error = null
    this.discoveryShort = false
    if (this.active) void this.replan()
    else void this.prefetch(true)
  }

  loading = $state(false)
  error = $state<string | null>(null)
  shortage = $state<WaveShortage | null>(null)
  /** Заранее подобранная порция — обложки на главной и мгновенный старт. */
  preview = $state<Track[]>([])
  /** Обложки на главной — «лицо» стиля волны. Задаются при подборе порции, включении и смене
   *  режима и **не меняются от перемотки**: они выбирают стиль, а не показывают очередь. */
  covers = $state<Track[]>([])
  /** «Волна по треку»: стиль сессии, держится во всех следующих порциях. */
  seed = $state<Track | null>(null)
  /** 👎 — чтобы кнопка показывала состояние. */
  disliked = $state<Set<string>>(new Set())
  private dislikeEdits = new Map<string, symbol>()

  active = $derived(player.context === WAVE_CONTEXT)

  /** Выданные рекомендации этой сессии: защита от повторной выдачи и учет пересборки. Стык порций
   *  для артистов берется из реальной очереди, куда также могли добавиться треки вручную. */
  private served = new Set<string>()
  /** Удалять при пересборке можно только конкретные строки, добавленные этой сессией. */
  private generatedEntries = new Map<number, { mode: string; day: string; generation: symbol } | null>()
  private paused = new Set<string>()
  private skipRun = new Map<string, number>()
  /** Дослушанные / лайкнутые в сессии — сиды следующих порций (новые в конце). */
  private good: Track[] = []
  /** Артисты, пропущенные в сессии хотя бы раз, — мягкий минус. */
  private skipped = new Set<string>()
  /** Треки с оценкой исхода < 0 (новые в конце): теги пропущенного — в минус следующим порциям. */
  private bad: Track[] = []
  /** Ключи основных артистов выданных треков для прежних ограничений (сохраняем даже вне живой очереди). */
  private servedArtists = new Map<string, string>()
  private previewAt = 0
  /** Сессия, под которой подобрана `preview` (её исходы лягут в тот же журнал). */
  private previewSid = ''
  private previewFilter = ''
  private observedOptions = ''
  private ownerRevision = $state(0)

  /** Чей это Mix: другой аккаунт — другая волна, перезапускать старт нельзя. */
  private ownerKey() {
    return JSON.stringify([account.user?.id ?? null, this.ownerRevision])
  }
  private preferencesKey() {
    return JSON.stringify([this.ownerKey(), this.sourceRevision, settings.waveOptionsRevision, firstArtists.selected.map(a => a.ref)])
  }
  /** Сессия играющей волны — id для `wave_events`. */
  private sid = ''
  private started = false
  /** Серия ранних пропусков: две подряд пересобирают «Далее» (docs/WAVE.md, этап 5). */
  private series = new SkipSeries()
  /** Новая сессия или уход в офлайн прекращают прежний подбор. */
  private epoch = 0
  /** Перестройка «Далее» отменяет только догрузку старого хвоста, не явный старт новой сессии. */
  private refillEpoch = 0
  // A slow request must not publish its error or release a newer request's spinner.
  private loadId = 0
  private loadKind: 'preview' | 'start' | 'more' | null = null
  private beginLoad(kind: 'preview' | 'start' | 'more') {
    this.loadKind = kind
    this.loading = true
    return ++this.loadId
  }
  private finishLoad(id: number) {
    if (id === this.loadId) {
      this.loadKind = null
      this.loading = false
    }
  }
  /** Последний заказ «Волны офлайн» — тот же список второй раз не отправляем. */
  private offlineKey = ''
  /** Идущий запрос следующей порции — чтобы дождаться его после пересборки. */
  private moreRun: Promise<void> | null = null
  /** «Свежего мало» уже сказали в этой сессии. */
  private freshNoted = false

  init() {
    if (this.started) return
    this.started = true
    offline.onChange(on => {
      if (!on) return
      this.epoch++
      this.finishLoad(++this.loadId)
      this.preview = []
      this.previewFilter = ''
    })
    onLibraryScopeChange(changed => {
      // Даже повторный вход в тот же аккаунт отменяет старые запросы.
      this.epoch++
      cancelRecommendationStart('mix')
      this.finishLoad(++this.loadId)
      this.moreRun = null
      this.dislikeEdits.clear()
      if (changed) {
        this.ownerRevision++
        this.source = null
        this.discoveryShort = false
        this.resetSession('', null)
        this.preview = []
        this.covers = []
        this.previewSid = this.previewFilter = this.offlineKey = ''
        this.previewAt = this.retries = 0
        this.error = this.shortage = null
        this.disliked = new Set()
      }
      void this.loadDisliked()
    })
    account.onSignedOut(() => {
      settings.mirror('wave.discovery', 'medium')
      settings.mirror('wave.track_language', 'any')
      settings.mirror('wave.genre', 'any')
    })
    void this.loadDisliked()
    player.onTrackEnd((t, listened, skipped, technical) => {
      if (!technical) this.onEnd(t, listened, skipped)
    })
    // «Похожие после очереди» (`general.similar_autoplay`): очередь кончилась — волна по последнему треку
    player.onQueueEnd = (last) => {
      // в офлайне волны нет — продолжение из скачанного дописывает автоплей (autoplay.svelte.ts)
      if (offline.on || player.context === WAVE_CONTEXT || player.context === RECAP_CONTEXT || isRoomContext(player.context) || player.repeat !== 'off' || !settings.get('general.similar_autoplay')) return false
      if (recommendationStartPending()) return false
      void this.startMode(last, false, undefined, true)
      return true
    }
    $effect.root(() => {
      $effect(() => {
        const key = this.preferencesKey()
        untrack(() => {
          if (this.observedOptions === key) return
          const replan = this.observedOptions !== '' && this.active && !offline.on
          this.observedOptions = key
          if (replan) void this.replan()
          if (this.previewFilter === key) return
          this.preview = []
          this.previewFilter = ''
          this.error = null
          this.shortage = null
          this.discoveryShort = false
          if (!this.active) this.covers = []
        })
      })
      $effect(() => {
        if (player.context !== WAVE_CONTEXT) return
        const left = player.order.length - 1 - player.pos
        if (left < PREFETCH_LEFT) untrack(() => void this.more())
      })
      // «Волна офлайн» (Система → Хранилище): следующие треки волны — в кэш треков заранее.
      // Заказ обновляется, когда меняется сам список следующих (новая порция, пропуск), Rust качает по одному.
      $effect(() => {
        if (player.context !== WAVE_CONTEXT || !settings.get('storage.wave_offline') || !settings.get('storage.cache_tracks')) return
        const refs = player.order
          .slice(player.pos + 1, player.pos + 1 + OFFLINE_AHEAD)
          .map((i) => player.tracks[i]?.ref)
          .filter((r): r is string => !!r)
        const key = refs.join(',')
        if (!refs.length || key === this.offlineKey) return
        this.offlineKey = key
        void api.prefetchTracks(refs).catch(() => {})
      })
    })
  }

  /** «Лицо» волны на главной (обложки), если его ещё нет. После перезапуска плеер мог восстановить
   *  очередь волны — тогда обложки берём из неё (текущий и следующие), иначе подбираем порцию. */
  ensureCovers() {
    if (this.covers.length) return
    if (this.active) {
      const next = player.order.slice(player.pos, player.pos + 3).map((i) => player.tracks[i]).filter(Boolean)
      if (next.length) {
        this.covers = next
        return
      }
    }
    void this.prefetch()
  }

  private retries = 0

  /** Подобрать порцию заранее (главная), не чаще раза в 10 минут. */
  async prefetch(force = false) {
    const key = this.preferencesKey()
    if (offline.on || (this.loading && !(force && this.loadKind === 'preview')) || (!force && this.previewFilter === key && this.preview.length && Date.now() - this.previewAt < 600_000)) return
    const epoch = this.epoch, id = this.beginLoad('preview')
    const current = () => !offline.on && epoch === this.epoch && id === this.loadId && key === this.preferencesKey()
    try {
      const sid = newSessionId()
      const tracks = await api.wavePortion({ source: this.source ?? undefined, exclude: [], paused_artists: [], ...ctx(sid) })
      if (!current()) return
      this.preview = tracks.filter(row => this.eligible(row, false))
      this.previewFilter = key
      this.previewSid = sid
      this.previewAt = Date.now()
      if (!this.active || !this.covers.length) this.covers = this.preview.slice(0, 3)
      this.error = null
      if (!this.active) {
        this.discoveryShort = !!tracks[0]?.wave_discovery_short
        this.shortage = waveShortageFromTracks(tracks)
      }
      this.retries = 0
    } catch (e) {
      if (!current()) return
      this.error = waveErrorText(e)
      if (!this.active) this.shortage = waveShortageFromError(e)
      // на старте сервисы могут ещё подключаться — пробуем ещё пару раз, чтобы главная не осталась пустой
      if (this.error !== t(WAVE_FILTER_EMPTY) && !this.covers.length && this.retries < 3) {
        this.retries++
        setTimeout(() => { if (current()) void this.prefetch(true) }, 4000 * this.retries)
      }
    } finally {
      this.finishLoad(id)
    }
  }

  /** Включить волну. `seed` — «Волна по треку»: только похожие на него; `withSeed` — он играет первым. */
  start(seed?: Track, withSeed = true, firstRef?: string): Promise<void> {
    return this.startMode(seed, withSeed, firstRef)
  }

  startFromRemote(allowed: () => boolean): Promise<void> {
    return this.startMode(undefined, true, undefined, false, allowed)
  }

  private startMode(seed: Track | undefined, withSeed: boolean, firstRef?: string, automatic = false,
                    allowed: () => boolean = () => true): Promise<void> {
    return startRecommendation('mix', undefined,
      signal => this.startWithRestarts(seed, withSeed, firstRef, MAX_START_RESTARTS, signal, allowed),
      () => { if (this.loadKind === 'start') this.finishLoad(this.loadId) },
      automatic)
  }

  /** Тело `start`. `restartsLeft` — сколько раз ещё можно перезапуститься из-за смены настроек во время загрузки. */
  private async startWithRestarts(seed: Track | undefined, withSeed: boolean, firstRef: string | undefined,
                                  restartsLeft: number, signal: AbortSignal, allowed: () => boolean): Promise<void> {
    if (!allowed()) return
    if (offline.on) {
      toast.show(t('Нет доступа к сети: включён офлайн-режим'))
      return
    }
    const epoch = ++this.epoch, intent = player.recommendationIntentGeneration
    const id = this.beginLoad('start')
    let tracks: Track[] = []
    let sid = ''
    const key = this.preferencesKey()
    const owner = this.ownerKey()
    const current = () => allowed() && !signal.aborted && !offline.on && epoch === this.epoch &&
      intent === player.recommendationIntentGeneration && key === this.preferencesKey()
    /** Старт устарел. Ушли в офлайн — говорим; сменились настройки волны (аккаунт, новый start/stop и выбор
     *  трека не в счёт) — запускаем заново с новыми настройками, `loading` при этом не гаснет; иначе молчим. */
    let retry = false, stale = false
    const dropStale = () => {
      if (signal.aborted || !allowed()) return
      if (offline.on) toast.show(t('Нет доступа к сети: включён офлайн-режим'))
      else retry = epoch === this.epoch && intent === player.recommendationIntentGeneration && owner === this.ownerKey()
      if (retry && restartsLeft <= 0) {
        retry = false
        toast.show(t('Сейчас режим не включился. Попробуй ещё раз.'))
      }
    }
    try {
      if (!seed && this.previewFilter === key && this.preview.length) {
        tracks = this.preview
        sid = this.previewSid
        this.preview = []
      } else {
        sid = newSessionId()
        tracks = await api.wavePortion({ source: this.source ?? undefined, seed: seed ?? null, ...ctx(sid) })
      }
      if (current()) {
        this.error = null
        this.shortage = waveShortageFromTracks(tracks)
      } else stale = true
    } catch (e) {
      if (current()) {
        this.error = waveErrorText(e)
        this.shortage = waveShortageFromError(e)
        toast.show(this.error)
        return
      }
      stale = true
    } finally {
      if (stale) dropStale()
      if (!retry) this.finishLoad(id)
    }
    if (stale) return retry ? this.startWithRestarts(seed, withSeed, firstRef, restartsLeft - 1, signal, allowed) : undefined
    this.discoveryShort = !!tracks[0]?.wave_discovery_short
    const rest = tracks.filter(row => row.ref !== seed?.ref && this.eligible(row, false))
    let list = seed && withSeed ? [seed, ...rest] : rest
    // «С этого трека» — клик по обложке на главной: он играет первым, остальные — следом
    const at = firstRef ? list.findIndex((t) => t.ref === firstRef) : -1
    if (at > 0) list = [list[at], ...list.slice(0, at), ...list.slice(at + 1)]
    if (!list.length) {
      toast.show(t('Sonar Mix пока нечего предложить'))
      return
    }
    // playList синхронно закрывает старый трек. До этого его режим и сессия должны оставаться прежними.
    player.shuffle = false
    const before = player.entryIds
    const installing = player.playList(list, 0, WAVE_CONTEXT, seed ? t('Sonar Mix по «{title}»', { title: seed.title }) : t('Sonar Mix'))
    if (before === player.entryIds || player.context !== WAVE_CONTEXT) return installing
    this.resetSession(sid, seed ?? null)
    for (const t of list) this.serve(t)
    this.noteFresh(list)
    // обложки — только если их ещё нет: клик по обложке выбирает стиль, сами обложки остаются
    if (!this.covers.length) this.covers = list.slice(0, 3)
    this.tagGeneratedEntries(before)
    await installing
  }

  private resetSession(sid: string, seed: Track | null) {
    this.sid = sid
    this.observedOptions = this.preferencesKey()
    this.less.clear()
    this.served = new Set()
    this.generatedEntries.clear()
    this.paused = new Set()
    this.skipRun = new Map()
    this.good = []
    this.bad = []
    this.skipped = new Set()
    this.servedArtists.clear()
    this.series.reset()
    this.seed = seed
    this.freshNoted = false
  }

  /** A separate Wave session can verify playable candidates without changing this Wave or the current queue. */
  seedCandidates(seed: Track, exclude: string[], sid: string): Promise<Track[]> {
    return api.wavePortion({ seed, exclude, n: 12, ...ctx(sid) })
  }

  get mode(): WaveMode {
    return settings.get('wave.mode')
  }

  /** Следующий режим по кругу. Волна играет — сразу переключается на новый режим, иначе
   *  заранее подбирается порция под него (обложки на главной). */
  async nextMode() {
    const i = WAVE_MODES.findIndex((m) => m.id === this.mode)
    await this.setMode(WAVE_MODES[(i + 1) % WAVE_MODES.length].id)
  }

  /** В активном миксе меняется только будущая выдача. Быстрое окно может запустить неактивный микс. */
  async setMode(mode: WaveMode, play = false) {
    const previous = this.mode
    settings.set('wave.mode', mode)
    if (this.active) {
      if (previous === mode) return
      this.preview = []
      this.observedOptions = this.preferencesKey()
      await this.replan()
      return
    }
    this.preview = []
    this.seed = null
    this.covers = []
    if (play) await this.start()
    else await this.prefetch(true)
  }

  /** Играет волна — пауза/продолжить, иначе — включить. */
  toggle() {
    if (this.active && player.current) void player.command('toggle')
    else void this.start()
  }

  /** Догрузить следующую порцию в конец очереди. Идёт запрос — ничего не делает. */
  more(): Promise<void> {
    if (offline.on) return Promise.resolve()
    if (this.loading) return this.moreRun ?? Promise.resolve()
    const run: Promise<void> = this.loadMore().finally(() => {
      if (this.moreRun === run) this.moreRun = null
    })
    this.moreRun = run
    return run
  }

  retryShortage(): Promise<void> {
    return this.active ? this.more() : this.prefetch(true)
  }

  private orderedTracks(): Track[] {
    return player.order.map(i => player.tracks[i]).filter(Boolean)
  }

  private async loadMore() {
    const epoch = this.epoch, refill = this.refillEpoch
    const key = this.preferencesKey()
    const id = this.beginLoad('more')
    const current = () => !offline.on && player.context === WAVE_CONTEXT &&
      epoch === this.epoch && refill === this.refillEpoch && key === this.preferencesKey()
    try {
      // If the user edits or reorders the queue during the request, use only a
      // batch picked for the new join. At most one retry per refill.
      for (let attempt = 0; attempt < 2; attempt++) {
        const queue = this.orderedTracks()
        const refs = queue.map(t => t.ref)
        const live = new Set(refs)
        const fingerprint = JSON.stringify(refs)
        const excluded = new Set([...this.served, ...refs])
        const tracks = await api.wavePortion({
          exclude: [...excluded],
          repeat_history: refs.slice(-REPEAT_HISTORY),
          source: this.source ?? undefined,
          paused_artists: [...new Set([...this.paused, ...this.less.values()])],
          seed: this.seed,
          session: this.good.slice(-SESSION_SEEDS),
          skipped_artists: [...this.skipped],
          skipped_tracks: this.bad.slice(-SESSION_BAD),
          served_artists: [
            ...Array.from(this.servedArtists).filter(([ref]) => !live.has(ref)).map(([, artist]) => artist),
            ...queue.map(artistKey),
          ],
          ...ctx(this.sid),
        })
        if (!current()) return
        if (JSON.stringify(this.orderedTracks().map(t => t.ref)) !== fingerprint) continue
        const fresh = tracks.filter(t => {
          if (excluded.has(t.ref) || !this.eligible(t, true)) return false
          excluded.add(t.ref)
          return true
        })
        for (const t of fresh) this.serve(t)
        this.noteFresh(fresh)
        if (fresh.length) {
          const before = player.entryIds
          const firstAdded = player.tracks.length
          const appending = player.addToQueue(fresh, false, false, true)
          this.tagGeneratedEntries(before, firstAdded)
          await appending
        }
        if (current()) {
          this.error = null
          this.shortage = waveShortageFromTracks(tracks)
          this.discoveryShort = !!tracks[0]?.wave_discovery_short
        }
        return
      }
    } catch (e) {
      if (current()) {
        this.error = waveErrorText(e)
        this.shortage = waveShortageFromError(e)
      }
    } finally {
      this.finishLoad(id)
    }
  }

  /** «Свежее»: в порции есть добор не из новинок — честно сказать один раз за сессию. */
  private noteFresh(tracks: Track[]) {
    if (this.freshNoted || !freshShort(this.mode, tracks)) return
    this.freshNoted = true
    toast.show(t('Свежего мало, добавил незнакомое'))
  }

  private tagGeneratedEntries(before: readonly number[], firstAdded = 0) {
    // playList/addToQueue install the IDs synchronously. Do not tag entries on
    // restore or after awaiting audio: a manual edit could already be there.
    if (player.context !== WAVE_CONTEXT || before === player.entryIds) return
    // addToQueue may regenerate missing IDs, but only appends rows to tracks.
    const mode = this.statMode()
    const generation = telemetry.mixGeneration
    const receipt = generation ? { mode, day: dayKey(new Date()), generation } : null
    for (const id of player.entryIds.slice(firstAdded)) {
      this.generatedEntries.set(id, receipt)
      if (receipt) telemetry.mixServed(mode, 1, receipt.day)
    }
  }

  /** Серия ранних пропусков: «Далее» подобрано под вкус, которого сейчас нет. Убираем ещё не
   *  игравшие треки волны, кроме ближайшего, и просим новую порцию с учётом пропусков. */
  private rebuild() {
    if (!this.active || !this.removeFuture(1, () => true).length) return
    this.refillEpoch++
    void this.refill()
  }

  private async replan() {
    if (offline.on || !this.active) return
    this.refillEpoch++
    this.removeFuture(player.blend?.started() ? 1 : 0, () => true)
    await this.refill()
  }

  canReduce(track: Track) {
    const name = normalized(artistKey(track))
    return this.active && !!name && !this.less.has(name) && (track.ref === player.current?.ref ||
      player.order.some(i => player.tracks[i]?.ref === track.ref && this.generatedEntries.has(player.entryIds[i])))
  }

  lessLike(track: Track) {
    if (!this.canReduce(track)) return
    const name = artistKey(track), key = normalized(name)
    const sid = this.sid, owner = this.ownerKey(), options = this.preferencesKey()
    this.less.set(key, name)
    this.refillEpoch++
    const removed = this.removeFuture(player.blend?.started() ? 1 : 0, row => credits(row).includes(key))
    void this.refill()
    toast.show(t('В этом миксе будет меньше треков этого артиста.'), 6500, {
      label: t('Отменить'),
      run: () => {
        if (!this.active || owner !== this.ownerKey() || this.sid !== sid || !this.less.delete(key)) return
        this.refillEpoch++
        const refs = new Set(this.orderedTracks().map(row => row.ref))
        const restore = options === this.preferencesKey() && !offline.on
          ? removed.filter(row => !refs.has(row.ref) && this.eligible(row, true)) : []
        if (restore.length) {
          const before = player.entryIds, first = player.tracks.length
          for (const row of restore) this.serve(row)
          void player.addToQueue(restore, false, false, true)
          this.tagGeneratedEntries(before, first)
        } else void this.refill()
      },
    })
  }

  private removeFuture(keep: number, match: (row: Track) => boolean) {
    const ids = player.entryIds
    const gone = player.dropUpNext(keep, (row, i) =>
      !player.pinnedIds?.has(ids[i]) && !player.manualIndices?.has(i) && (this.generatedEntries.has(ids[i]) || !this.sid) && match(row), false)
    if (!gone.length) return gone
    const remaining = new Set(player.entryIds)
    const today = dayKey(new Date())
    for (const id of ids) {
      if (remaining.has(id)) continue
      const receipt = this.generatedEntries.get(id)
      // Прошлые сутки могли уже уйти на сервер. Не трогаем их и не списываем выдачу из другого дня.
      if (receipt && receipt.day === today && receipt.generation === telemetry.mixGeneration) telemetry.mixServed(receipt.mode, -1, today)
      this.generatedEntries.delete(id)
    }
    // убранные не звучали — вернуть их в пул, иначе до конца сессии они выпадут из волны
    for (const t of gone) this.unserve(t)
    return gone
  }

  private async refill() {
    // запрос, что шёл до пересборки, закончится и выбросит свою порцию — ждём его и просим заново
    const current = captureLibraryScope(), generation = this.refillEpoch, sid = this.sid
    await this.moreRun
    if (current() && generation === this.refillEpoch && sid === this.sid && player.context === WAVE_CONTEXT) await this.more()
  }

  private async loadDisliked() {
    const current = captureLibraryScope()
    const refs = await api.dislikedRefs().catch(() => null)
    if (!refs || !current()) return
    const next = new Set(refs)
    // Если кнопка нажата после начала чтения, это решение новее ответа базы.
    for (const ref of this.dislikeEdits.keys()) {
      if (this.disliked.has(ref)) next.add(ref)
      else next.delete(ref)
    }
    this.disliked = next
  }

  isDisliked(ref: string | null | undefined) {
    return !!ref && this.disliked.has(ref)
  }

  /** 👎: больше не ставить; если это текущий трек — сразу следующий. Повторно — отменить. */
  async dislike(track: Track) {
    const scope = captureLibraryScope()
    const edit = Symbol()
    this.dislikeEdits.set(track.ref, edit)
    const current = () => scope() && this.dislikeEdits.get(track.ref) === edit
    const on = !this.disliked.has(track.ref)
    const next = new Set(this.disliked)
    if (on) next.add(track.ref)
    else next.delete(track.ref)
    this.disliked = next
    try {
      await api.waveFeedback(on ? 'dislike' : 'undislike', track)
    } catch (e) {
      if (!current()) return
      const restored = new Set(this.disliked)
      if (on) restored.delete(track.ref)
      else restored.add(track.ref)
      this.disliked = restored
      toast.show(errorText(e))
      return
    }
    if (!current()) return
    if (!on) {
      toast.show(t('Трек снова может попасть в Sonar Mix'))
      return
    }
    toast.show(t('Больше не поставим этот трек'))
    if (player.current?.ref === track.ref) void player.next()
  }

  private serve(t: Track) {
    this.served.add(t.ref)
    this.servedArtists.set(t.ref, artistKey(t))
  }

  /** Режим для суточной сводки: «волна по треку» — своим режимом `seed`, иначе настроение. */
  private statMode(): string {
    return this.seed ? 'seed' : this.mode
  }

  /** Обратное `serve`: трек так и не прозвучал. */
  private unserve(t: Track) {
    this.served.delete(t.ref)
    this.servedArtists.delete(t.ref)
  }

  private onEnd(t: Track, listened: number, skipped: boolean) {
    if (player.context !== WAVE_CONTEXT) return
    const artist = artistKey(t)
    const r = reward({
      listenedMs: listened,
      durationMs: t.duration_ms,
      manualSkip: skipped,
      liked: library.isLiked(t.ref),
      disliked: this.disliked.has(t.ref),
    })
    // обезличенная суточная сводка (privacy.improve_mix): исход, темп и тон из анализа сведения, если он есть в кэше; без названий и id
    const id = player.entryIds[player.order[player.pos]]
    const receipt = this.generatedEntries.get(id)
    if (receipt && receipt.generation === telemetry.mixGeneration) {
      this.generatedEntries.set(id, null)
      const an = player.blendAnalysisOf?.(t.ref) ?? null
      telemetry.mixEnded({
        mode: receipt.mode,
        ref: t.ref,
        listenedMs: listened,
        durationMs: t.duration_ms,
        skipped,
        bpm: an?.bpm ?? null,
        key: an?.key ?? null,
        genre: null, // у трека на ПК жанра нет (`Track` без тегов)
      })
    }
    // исход каждого трека волны — в журнал `wave_events` (по нему `wave_stats` и подбор весов)
    if (this.sid) void api.waveFeedback('end', t, listened, { sessionId: this.sid, reward: r }).catch(() => {})
    // ручной пропуск с минусом — в `skips` (минус артисту и треку)
    if (skipped && r < 0) void api.waveFeedback('skip', t, listened).catch(() => {})
    if (r < 0) {
      this.skipped.add(artist)
      this.bad = [...this.bad.filter((x) => x.ref !== t.ref), t].slice(-SESSION_BAD * 2)
    }
    // пауза артиста — два ранних пропуска подряд (−1; 👎 — тоже не «зашло», но считаем отдельно)
    if (r === -1) {
      const n = (this.skipRun.get(artist) ?? 0) + 1
      this.skipRun.set(artist, n)
      if (n >= 2) this.paused.add(artist)
    } else {
      this.skipRun.delete(artist)
    }
    // зашло (≥ +1: дослушал или лайкнул) — волна дальше тянется к этому треку
    if (r >= 1) {
      this.skipped.delete(artist)
      this.bad = this.bad.filter((x) => x.ref !== t.ref)
      this.good = [...this.good.filter((x) => x.ref !== t.ref), t]
    }
    // два ранних пропуска подряд — пересобрать «Далее». Хук зовётся до смены трека (`next`, `jumpTo`),
    // поэтому очередь трогаем после: микрозадача идёт, когда плеер уже переключил позицию.
    if (this.series.push(r, skipped, Date.now())) {
      const session = this.sid, current = captureLibraryScope()
      queueMicrotask(() => { if (current() && this.sid === session) this.rebuild() })
    }
  }
}

export const wave = new Wave()
