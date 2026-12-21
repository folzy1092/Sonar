// Режим «Клипы» в окне: автомат `controller.ts` с настоящими зависимостями — поиск `clip_search` (только
// название, исполнители и длительность), офлайн-режим, плеер, локальный видеофон и память выбора на этом устройстве.
// Флаг режима — только на эту сессию окна: в настройки не пишется и при новом запуске не включается сам.
import { SEEK_STEP_SEC } from '../hotkeys-core'
import { onMount, untrack } from 'svelte'
import { api, type Track } from '../api'
import releaseEnabled from './release-enabled.json'
import { remoteFlags } from '../remote-flags.svelte'
import { offline } from '../offline.svelte'
import { player } from '../../player/player.svelte'
import { deviceVideo } from '../local-video/device.svelte'
import { ClipController, type ClipTrack, type ClipView } from './controller'
import { readClipMemory, type ClipMemory } from './memory'
import { VideoTransport } from './transport'
import type { YtCommand } from './yt-embed'
import { INTRO_STEP, readIntro, setIntro, songSec, videoSecFor } from './clip-time'

const MEMORY_KEY = 'sonar.clip.watch-links.v1'
const INTRO_KEY = 'sonar.clip.intro.v1'

export function loadClipMemory(): ClipMemory {
  try { return readClipMemory(JSON.parse(localStorage.getItem(MEMORY_KEY) ?? 'null')) } catch { return readClipMemory(null) }
}

class ClipSession {
  view = $state.raw<ClipView>({ kind: 'off' })
  /** Растёт на каждую запись памяти — ручная ссылка перечитывает сохранённый выбор. */
  memoryRevision = $state(0)
  readonly ctl = new ClipController({
    offline: () => offline.on,
    remotelyDisabled: () => this.unavailable,
    search: ({ title, artists, durationMs }) => api.clipSearch(title, artists, durationMs),
    // свой видеофон — только если он включён на этом устройстве: иначе показывать нечего, ищем клип
    hasLocal: async (ref) => {
      if (!deviceVideo.enabled) return false
      await deviceVideo.load(ref)
      return !!deviceVideo.entry(ref).file
    },
    readMemory: () => loadClipMemory(),
    writeMemory: (memory) => this.saveMemory(memory),
    // pause() меняет HTMLMediaElement.paused сразу, а реактивный player.playing обновится событием позже.
    // Ошибка видео в этот промежуток всё равно должна вернуть прерванный трек.
    playing: () => player.media ? !player.media.paused : player.playing,
    currentRef: () => player.current?.ref ?? null,
    frameAvailable: () => !!this.sender && !this.video.covered && document.visibilityState === 'visible',
    frameCommand: cmd => this.sender?.(cmd),
    pause: () => player.pause(),
    resume: () => { void player.play(false) },
    position: () => player.positionMs,
    seek: (ms) => player.seek(ms),
    next: () => { void player.next(false) },
    transitioning: () => player.transitioning,
    blending: () => player.blendOn,
    later: (fn, ms) => { const t = setTimeout(fn, ms); return () => clearTimeout(t) },
  })

  /** Видео — источник звука и времени (снимок для панели; меняется по событиям плеера YouTube). */
  driving = $state(false)
  /** Видео играет / пользователь не на паузе — для кнопки «играть/пауза». */
  videoPlaying = $state(false)
  videoWant = $state(true)
  videoDurationMs = $state(0)
  buffering = $state(false)
  bufferedPercent = $state<number | null>(null)
  /** С какой секунды ролика начинается песня — для текущей пары «запись + ролик». */
  introSec = $state(0)
  private intro = readIntroSafe()

  /** Мост к плееру YouTube: команды отправляет `ClipStage` (он владеет iframe). */
  private sender: ((func: YtCommand, args?: unknown[]) => void) | null = null
  readonly video = new VideoTransport({
    send: (func, args) => this.sender?.(func, args),
    now: () => performance.now(),
    later: (fn, ms) => { const t = setTimeout(fn, ms); return () => clearTimeout(t) },
    paused: (key, paused) => { const [ref, id] = splitKey(key); this.ctl.videoPaused(ref, id, paused) },
    blocked: (key) => { const [ref, id] = splitKey(key); this.ctl.videoStartTimeout(ref, id) },
  })

  constructor() {
    let lastInstance: number | null = null
    // медиаклавиши, пульт, мини-плеер и быстрое окно спрашивают режим клипа первым (`player.command`)
    player.commandHook = (cmd) => this.handles(cmd)
    // медиапанель Windows показывает состояние видео, иначе её кнопка «играть» при идущем клипе ничего не делает
    player.mediaPlayingHook = () => (this.driving ? this.video.want : null)
    this.ctl.subscribe(v => {
      this.view = v
      const key = v.kind === 'video' ? `${v.ref}|${v.video.id}` : null
      const instance = v.kind === 'video' ? v.instance : null
      if (key !== this.video.key || instance !== lastInstance) {
        lastInstance = instance
        this.video.bind(key, v.kind === 'video' ? v.video.startSec : 0)
        this.introSec = key ? this.intro[key] ?? 0 : 0
      }
      this.video.setActive(this.ctl.driving)
      if (this.driving !== this.ctl.driving) { this.driving = this.ctl.driving; player.refreshMedia() }
    })
    this.video.subscribe(() => {
      this.videoPlaying = this.video.playing
      this.buffering = this.video.buffering
      this.bufferedPercent = this.video.bufferedFraction === null ? null : Math.floor(this.video.bufferedFraction * 100)
      const want = this.video.want
      if (this.videoWant !== want && this.driving) { this.videoWant = want; player.refreshMedia() }
      else this.videoWant = want
      this.videoDurationMs = Math.round(this.video.durationSec * 1000)
    })
  }

  /** `ClipStage` подключает отправку команд своему iframe; null — плеера нет. */
  connect(send: ((func: YtCommand, args?: unknown[]) => void) | null) { this.sender = send }

  // ——— нижняя панель Sonar, пока источник — видео ———

  /** Секунда песни сейчас (по видео, с учётом начала песни в ролике). */
  songMs(ts?: number) { return Math.max(0, songSec(this.video.positionSec(ts), this.introSec) * 1000) }
  /** Секунда ролика сейчас, мс — для ползунка и времени. */
  videoMs(ts?: number) { return this.video.positionSec(ts) * 1000 }
  toggle() { this.video.toggle() }
  seekVideoMs(ms: number) { this.video.seek(ms / 1000) }
  /** Клик по строке песни: время песни → время ролика. */
  seekSongSec(sec: number) { this.video.seek(videoSecFor(sec, this.introSec)) }
  /** «Назад»: в начало ролика, а с самого начала — предыдущий трек очереди Sonar. */
  prev() {
    if (this.video.positionSec() > 3) { this.video.seek(0); return }
    // у музыки своя позиция (она на паузе) — без сброса «назад» перемотал бы её, а не сменил трек
    player.seek(0)
    void player.prev()
  }

  /** Команда (hotkeys.svelte.ts `run`, `player.command`): пока источник — видео, играть/пауза и перемотка идут ему. */
  handles(action: string): boolean {
    if (this.unavailable) { this.ctl.enforceRemoteOff(); return false }
    if (this.view.kind === 'video' && this.view.phase === 'starting') {
      if (action === 'pause' || (action === 'toggle' && player.playing)) return this.ctl.cancelStarting(true)
      if (action === 'toggle' || (action === 'play' && !player.playing)) this.ctl.cancelStarting()
      // Обычный play управляет музыкой; подтвержденным видео она станет только после PLAYING.
    }
    if (!this.driving) return false
    switch (action) {
      case 'toggle': this.toggle(); return true
      // медиаклавиши «играть» / «пауза» — состояние видео, а не музыки: лишний «играть» ничего не запускает
      case 'play': if (!this.video.want) this.toggle(); return true
      case 'pause': if (this.video.want) this.toggle(); return true
      case 'seek_back': this.video.seek(this.video.positionSec() - SEEK_STEP_SEC); return true
      case 'seek_fwd': this.video.seek(this.video.positionSec() + SEEK_STEP_SEC); return true
      case 'prev': this.prev(); return true
      default: return false
    }
  }

  /** Подстройка начала песни в ролике (меню видео): шаг ±0,5 с, 0 — сброс. */
  nudgeIntro(steps: number) { this.setIntroSec(steps === 0 ? 0 : this.introSec + steps * INTRO_STEP) }
  setIntroSec(sec: number) {
    const key = this.video.key
    if (!key || this.unavailable) return
    this.intro = setIntro(this.intro, key, sec)
    this.introSec = this.intro[key] ?? 0
    try { localStorage.setItem(INTRO_KEY, JSON.stringify(this.intro)) } catch { /* до конца сессии */ }
  }

  saveMemory(memory: ClipMemory) {
    try { localStorage.setItem(MEMORY_KEY, JSON.stringify(memory)) } catch { /* выбор живёт до конца сессии */ }
    this.memoryRevision++
  }

  get released() { return releaseEnabled }
  get unavailable() { return !this.released || this.remotelyDisabled }
  get remotelyDisabled() { return remoteFlags.off('clips') }
  get enabled() { return this.view.kind !== 'off' }
  /** На месте обложки — экран клипа (видео, поиск, выбор, причина). Локальный файл и пропуск — обычный плеер. */
  get staged() { return !['off', 'idle', 'local', 'skipped'].includes(this.view.kind) }
  get local() { return this.view.kind === 'local' }
}

export function splitKey(key: string): [string, string] {
  const cut = key.lastIndexOf('|')
  return [key.slice(0, cut), key.slice(cut + 1)]
}

function readIntroSafe() {
  try { return readIntro(JSON.parse(localStorage.getItem(INTRO_KEY) ?? 'null')) } catch { return readIntro(null) }
}

export const clips = new ClipSession()

/** Запись для сопоставления: перезалив — под настоящим артистом, не под загрузившим. */
export function clipTrack(track: Track | null, shown: { title: string; artist: string } | null): ClipTrack | null {
  if (!track) return null
  return { ref: track.ref, title: shown?.title ?? track.title, artist: shown?.artist ?? track.artist,
    artists: shown ? [shown.artist] : track.artists.map(a => a.name), durationMs: track.duration_ms || undefined }
}

let clipFlagWired = false

/** Подключить режим к открытому полноэкранному плееру (зовётся при создании компонента). */
export function useClipScreen(record: () => ClipTrack | null) {
  const ctl = clips.ctl
  // Режим окна переживает закрытие плеера. Следим до конца сессии, чтобы
  // полученный в закрытом плеере флаг не дал самовольно включить клип после истечения срока.
  if (!clipFlagWired) {
    clipFlagWired = true
    $effect.root(() => {
      $effect(() => {
        if (clips.remotelyDisabled) untrack(() => { ctl.enforceRemoteOff(); deviceVideo.stopRemotely() })
      })
    })
  }
  if (!clips.released) return
  $effect(() => {
    const r = record()
    untrack(() => ctl.setTrack(r))
  })
  // Один слушатель на открытие экрана. setVisible синхронно уведомляет подписчиков, которые читают
  // driving и данные плеера: в реактивном effect это подписывало cleanup на сам переход к видео.
  onMount(() => {
    const changed = () => ctl.setVisible(document.visibilityState === 'visible')
    changed()
    document.addEventListener('visibilitychange', changed)
    return () => {
      document.removeEventListener('visibilitychange', changed)
      ctl.setVisible(false)
    }
  })
  $effect(() => {
    void offline.on
    untrack(() => ctl.networkChanged())
  })
  let was = untrack(() => player.playing)
  $effect(() => {
    const now = player.playing
    if (now && !was) untrack(() => ctl.sonarStarted())
    was = now
  })
}
