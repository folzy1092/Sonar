// Горячие клавиши (Приложение → Клавиши, hotkeys.rs). Где действуют — `hotkeys.scope`:
// «В приложении» — только нажатия внутри окна (handleKey); «Поверх окон» — ещё и по всей системе, пока
// открыто мини-окно; «Везде» — всегда, даже из трея. По всей системе сочетания ставит Rust, нажатие
// приходит событием `hotkey`, кроме «Показать / скрыть окно» — его Rust делает сам. Поиск, текст,
// очередь и настройки — только внутри окна (можно голую клавишу, `/`).
import { untrack } from 'svelte'
import { api, onHotkey } from './api'
import { isMac } from './desktop-platform'
import { isTauri } from './tauri'
import { DEFAULTS, settings } from './settings.svelte'
import { library } from './library.svelte'
import { mini } from './mini.svelte'
import { player } from '../player/player.svelte'
import { wave } from '../player/my-wave.svelte'
import { lyrics } from '../lyrics/lyrics.svelte'
import { router } from '../app/router.svelte'
import { lyricsAvail, sidePane } from '../app/side-pane.svelte'
import { settingsPanel } from '../pages/settings-section.svelte'
import { reservedSystemShortcut, actionFor, comboFrom, globalMap, keyboardCode, SEEK_STEP_SEC, spaceAction, takesText, withCombo, withoutCombo, type HotkeyAction } from './hotkeys-core'
import { clips } from './clips/session.svelte'

export { comboFrom, comboLabel, HOTKEY_ACTIONS, isLocalAction, isOutsideAction, windowOnly, type HotkeyAction, type HotkeyScope } from './hotkeys-core'

const SEEK_STEP_MS = SEEK_STEP_SEC * 1000
const VOLUME_STEP = 0.05

/** Сочетания с поправкой на действия, которых не было в сохранённой карте (новые — по умолчанию). */
export function effectiveMap(): Record<string, string> {
  const map = { ...DEFAULTS['hotkeys.map'], ...settings.get('hotkeys.map') }
  // Старые назначения из Windows могут совпадать с выходом, блокировкой и поиском macOS.
  if (isMac) for (const [action, combo] of Object.entries(map)) {
    if (!reservedSystemShortcut(combo)) continue
    const fallback = DEFAULTS['hotkeys.map'][action] ?? ''
    map[action] = Object.values(map).includes(fallback) || settings.get('hotkeys.quick') === fallback ? '' : fallback
  }
  return map
}

/** При вводе не отнимаем у редактора даже сочетания с модификаторами. */
export function typing(target: EventTarget | null): boolean {
  return target instanceof HTMLElement && (takesText(target)
    || !!target.closest('[role="textbox"], [role="searchbox"]'))
}

/** Локальные меню, окна и их кнопки открытия оставляют пробел для обычного действия элемента.
 * Весь полноэкранный плеер тоже имеет role="dialog", но не является таким меню. */
const NATIVE_SPACE = '[data-queue-selection-keys], [data-lyric-card-selection-keys], [data-local-menu], [role="alertdialog"], [aria-modal="true"], [role="menu"], [role="listbox"], button[aria-haspopup="listbox"], button[aria-haspopup="dialog"], button[aria-haspopup="menu"]'

function takesSpace(target: EventTarget | null): boolean {
  return typing(target) || (target instanceof Element && !!target.closest(NATIVE_SPACE))
}

class Hotkeys {
  /** Действия, чьё сочетание не встало (занято другой программой). */
  failed = $state<string[]>([])
  /** Идёт запись нового сочетания — свои снимаем, чтобы нажатие не сработало как команда. */
  suspended = $state(false)
  /** Что сейчас стоит по всей системе — внутри окна их не дублируем (Rust пришлёт сам). */
  private global = $state<Record<string, string>>({})
  /** Клавиша, нажатие которой стало командой: её отпускание не должно «нажать» кнопку в фокусе (пробел, Enter). */
  private eatUp: string | null = null
  private started = false
  private editing = $state(false)
  private revision = 0

  init(listen: typeof onHotkey | null = isTauri ? onHotkey : null) {
    if (this.started || !listen) return
    this.started = true
    // Пока редактируют текст внутри Sonar, снимем и системные сочетания. Иначе
    // RegisterHotKey поглотит ввод ещё до keydown. При уходе в другое окно вернём их.
    const focused = () => { this.editing = document.hasFocus() && typing(document.activeElement) }
    focused()
    document.addEventListener('focusin', focused)
    document.addEventListener('focusout', () => queueMicrotask(focused))
    window.addEventListener('focus', focused)
    window.addEventListener('blur', () => { this.editing = false })
    listen(a => {
      if (!this.suspended && !this.editing && this.global[a] && !this.failed.includes(a)) this.run(a)
    })
    $effect.root(() => {
      $effect(() => {
        if (!settings.loaded) return
        const map = this.suspended || this.editing ? {} : globalMap(effectiveMap(), settings.get('hotkeys.scope'), mini.open || mini.overlayOpen)
        untrack(() => void this.apply(map))
      })
    })
  }

  private async apply(map: Record<string, string>) {
    const revision = ++this.revision
    this.global = map
    const failed = await api.setHotkeys(map).catch(() => Object.keys(map))
    if (revision === this.revision && !this.editing) this.failed = failed
  }

  /** Нажатие внутри окна (App.svelte). `true` — нажатие стало командой. */
  handleKey(e: KeyboardEvent): boolean {
    if (this.suspended || e.defaultPrevented || e.isComposing) return false
    const combo = comboFrom(e, true)
    if (!combo || (combo === 'Space' && takesSpace(e.target))) return false
    if (typing(e.target)) return false
    const action = actionFor(effectiveMap(), combo)
    if (!action || (this.global[action] === combo && !this.failed.includes(action))) return false
    e.preventDefault()
    this.eatUp = keyboardCode(e)
    // зажатая клавиша повторяется: громкость и перемотку — пусть, остальное — один раз
    if (e.repeat && !['volume_up', 'volume_down', 'seek_back', 'seek_fwd'].includes(action)) return true
    this.run(action)
    return true
  }

  /** Голый пробел — «Играть / пауза» где бы ни стоял фокус (App.svelte, фаза захвата — раньше кнопок и строк
   *  списка, которые иначе «нажимаются» пробелом). Не трогаем поля ввода, подтверждения и меню. */
  handleSpace(e: KeyboardEvent): boolean {
    if (this.suspended || e.isComposing || keyboardCode(e) !== 'Space') return false
    if (e.ctrlKey || e.altKey || e.metaKey || e.shiftKey) return false
    if (takesSpace(e.target)) return false
    e.preventDefault()
    e.stopPropagation()
    this.eatUp = keyboardCode(e)
    if (!e.repeat) this.run(spaceAction(effectiveMap()))
    return true
  }

  /** Отпускание клавиши-команды (App.svelte): пробел на кнопке в фокусе срабатывает на отпускании — гасим. */
  handleKeyUp(e: KeyboardEvent) {
    if (keyboardCode(e) !== this.eatUp) return
    this.eatUp = null
    e.preventDefault()
  }

  run(action: string) {
    // player.command сам спрашивает режим клипа, затем комнату и только потом локальные деки.
    if (action === 'toggle' || action === 'next' || action === 'prev') return void player.mediaControl(action)
    if (clips.handles(action)) return
    switch (action) {
      case 'seek_back':
        return player.seek(Math.max(0, player.positionMs - SEEK_STEP_MS))
      case 'seek_fwd':
        return player.seek(player.positionMs + SEEK_STEP_MS)
      case 'volume_up':
        return player.setVolume(player.volume + VOLUME_STEP)
      case 'volume_down':
        return player.setVolume(player.volume - VOLUME_STEP)
      case 'mute':
        return player.toggleMute()
      case 'shuffle':
        return player.toggleShuffle()
      case 'repeat':
        return player.cycleRepeat()
      case 'like':
        return void (player.current && library.toggleLike(player.current))
      case 'search':
        return this.focusSearch()
      case 'lyrics':
      case 'queue':
        return sidePane.toggle(action, lyricsAvail(lyrics.status, lyrics.ref, player.current?.ref ?? null) === 'yes')
      case 'settings':
        return settingsPanel.toggle()
      case 'wave':
        return void wave.toggle()
      case 'mini':
        return void mini.toggle()
      case 'overlay':
        return void mini.overlay()
    }
  }

  private focusSearch() {
    if (router.page !== 'search') router.go('search')
    // строка поиска появляется вместе со страницей — ждём кадр
    requestAnimationFrame(() => document.querySelector<HTMLInputElement>('[data-music-query]')?.focus())
  }

  set(action: HotkeyAction, combo: string) {
    // то же сочетание у другого действия (или у быстрого окна) — снимаем там, чтобы не было двух на одно
    settings.set('hotkeys.map', withCombo(effectiveMap(), action, combo))
    if (combo && settings.get('hotkeys.quick') === combo) settings.set('hotkeys.quick', '')
  }

  /** «Вернуть по умолчанию»: сочетания команд — как с завода, кроме совпавшего с быстрым окном. */
  resetMap() {
    settings.set('hotkeys.map', withoutCombo(DEFAULTS['hotkeys.map'], settings.get('hotkeys.quick')))
  }

  /** Сочетание быстрого окна (Ctrl+K). Занято другим действием — там снимается. */
  setQuick(combo: string) {
    settings.set('hotkeys.quick', combo)
    if (combo) settings.set('hotkeys.map', withoutCombo(effectiveMap(), combo))
  }
}

export const hotkeys = new Hotkeys()
