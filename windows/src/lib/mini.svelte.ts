// Мини-окно и оверлей (mini.rs): главное окно раздаёт состояние плеера событием `mini:state`, плашки
// шлют команды `mini:cmd` (play / prev / next / like). Звук всегда в главном окне. Оверлею вдобавок
// уходит вид (`overlay:look`), а «Появляться само» следит, на экране ли Sonar (lib/overlay.ts).
import { emit, listen } from '@tauri-apps/api/event'
import { invoke } from '@tauri-apps/api/core'
import { getCurrentWindow } from '@tauri-apps/api/window'
import { isTauri } from './tauri'
import { settings } from './settings.svelte'
import { OverlayRequests, autoStep, overlayLayout, type OverlayLayout, type OverlayLook } from './overlay'
import { player } from '../player/player.svelte'
import { library } from './library.svelte'

export interface MiniState {
  title: string | null
  artist: string | null
  cover_url: string | null
  playing: boolean
  liked: boolean
  has: boolean
  next: string | null
}

export type MiniCmd = 'toggle' | 'prev' | 'next' | 'like'

/** Как часто «Появляться само» проверяет, на экране ли окно Sonar, мс. */
const AUTO_CHECK_MS = 1000

class Mini {
  /** Мини-окно открыто — кнопка в плеере подсвечена. */
  open = $state(false)
  /** Оверлей открыт. */
  overlayOpen = $state(false)
  /** Оверлей открыл сам Sonar («Появляться само») — сам и закроет, когда окно вернётся. */
  private overlayAuto = $state(false)
  private buildBlocked = $state(false)
  private started = false
  /** Все `overlay_window` — через одну очередь (lib/overlay.ts), чтобы окно не строилось дважды. */
  private requests = new OverlayRequests((args) => invoke<boolean>('overlay_window', args))
  /** Предыдущая проверка «Появляться само» ещё идёт. */
  private checking = false

  private layout(): OverlayLayout {
    const g = settings.get.bind(settings)
    return overlayLayout(g('overlay.mode'), g('overlay.width'), g('overlay.height'), g('overlay.scale'), g('overlay.position'), g('overlay.monitor'))
  }

  private look(): OverlayLook {
    const g = settings.get.bind(settings)
    return { mode: g('overlay.mode'), shape: g('overlay.shape'), opacity: g('overlay.opacity'), scale: g('overlay.scale') }
  }

  setInstalledBuildBlocked(blocked: boolean) {
    if (this.buildBlocked === blocked) return
    this.buildBlocked = blocked
    if (!blocked || !this.started) return
    if (this.open) void this.toggle()
    void this.overlay(false)
  }

  /** Горячая клавиша и «Показать сейчас»: открыть / закрыть оверлей. В режиме «Отключен» не открывается. */
  async overlay(show = !this.overlayOpen, auto = false) {
    if (!isTauri || (show && (this.buildBlocked || settings.get('overlay.mode') === 'off'))) return
    try {
      this.overlayOpen = await this.requests.set(show, this.layout())
      if (this.overlayOpen && this.buildBlocked) return void this.overlay(false)
      this.overlayAuto = this.overlayOpen && auto
      if (this.overlayOpen) this.push()
    } catch {
      this.overlayOpen = false
      this.overlayAuto = false
    }
  }

  /** Кнопка в плеере: открыть / закрыть. */
  async toggle() {
    if (!isTauri || (this.buildBlocked && !this.open)) return
    try {
      this.open = await invoke<boolean>('mini_window', { show: !this.open })
      if (this.open && this.buildBlocked) return void this.toggle()
      if (this.open) this.push()
    } catch {
      this.open = false
    }
  }

  private state(): MiniState {
    const t = player.current
    const next = player.nextTrackPreview
    return {
      next: next ? [next.title, next.artist].filter(Boolean).join(' · ') : null,
      title: t?.title ?? null,
      artist: t?.artist ?? null,
      cover_url: t?.cover_url ?? null,
      playing: player.playing,
      liked: library.isLiked(t?.ref),
      has: !!t,
    }
  }

  private push() {
    void emit('mini:state', this.state()).catch(() => {})
    if (this.overlayOpen) void emit('overlay:look', this.look()).catch(() => {})
  }

  /** «Появляться само»: окно Sonar свернули или спрятали в трей — открыть, вернули — закрыть. */
  private async autoCheck() {
    const g = settings.get.bind(settings)
    if (this.buildBlocked || this.checking || (!g('overlay.auto') && !this.overlayAuto)) return
    this.checking = true
    try {
      await this.autoStepNow()
    } finally {
      this.checking = false
    }
  }

  private async autoStepNow() {
    const g = settings.get.bind(settings)
    const w = getCurrentWindow()
    const mainShown = (await w.isVisible()) && !(await w.isMinimized())
    const step = autoStep({
      auto: g('overlay.auto'),
      mode: g('overlay.mode'),
      mainShown,
      miniOpen: this.open,
      overlayOpen: this.overlayOpen,
      openedByAuto: this.overlayAuto,
    })
    if (step) await this.overlay(step === 'open', true)
  }

  /** Главное окно: раздаёт состояние и слушает команды мини-окна. */
  start() {
    if (this.started || !isTauri) return
    this.started = true
    const stopEffects = $effect.root(() => {
      $effect(() => {
        if (this.buildBlocked || settings.get('overlay.mode') === 'off') return
        if (!settings.get('overlay.auto') && !this.overlayAuto) return
        const timer = setInterval(() => void this.autoCheck().catch(() => {}), AUTO_CHECK_MS)
        return () => clearInterval(timer)
      })
      $effect(() => {
        void [player.current?.ref, player.playing, library.liked]
        if (this.open || this.overlayOpen) this.push()
      })
      // поменяли оверлей в настройках, пока он на экране, — переставить и перерисовать сразу
      $effect(() => {
        const layout = this.layout()
        const look = this.look()
        // «Отключен» закрывает окно всегда, даже если мы считаем его закрытым (мог остаться сирота)
        const sent = this.requests.onSettings(look.mode, this.overlayOpen, layout)
        if (!sent) return
        if (look.mode === 'off') {
          // overlayAuto сбрасываем и после ответа: идущий автопоказ мог поставить его заново
          const closed = (open: boolean) => ((this.overlayOpen = open), (this.overlayAuto = false))
          void sent.then(closed, () => closed(false))
          this.overlayAuto = false
          return
        }
        void sent.catch(() => {})
        void emit('overlay:look', look).catch(() => {})
      })
    })
    const subscriptions = [
      listen('overlay:hello', () => {
        this.overlayOpen = true
        this.push()
      }),
      listen('overlay:bye', () => {
        this.overlayOpen = false
        this.overlayAuto = false
        void this.requests.set(false, this.layout()).catch(() => {})
      }),
      listen('mini:hello', () => {
        this.open = true
        this.push()
      }),
      // плашка закрывается — главное окно само добивает её через Rust (на случай, если её страница
      // зависла и закрыться сама не может)
      listen('mini:bye', () => {
        this.open = false
        void invoke('mini_window', { show: false }).catch(() => {})
      }),
      listen<MiniCmd>('mini:cmd', (e) => {
        const t = player.current
        if (e.payload === 'toggle') void player.command('toggle')
        else if (e.payload === 'next') void player.command('next')
        else if (e.payload === 'prev') void player.command('prev')
        else if (e.payload === 'like' && t) void library.toggleLike(t)
      }),
    ].map(p => p.catch(() => undefined))
    return () => {
      this.started = false
      stopEffects()
      for (const sub of subscriptions) void sub.then(stop => stop?.())
    }
  }
}

export const mini = new Mini()
