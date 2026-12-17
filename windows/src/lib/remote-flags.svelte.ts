// Дистанционное отключение функций (docs/RELIABILITY_7.md п. 6). Подпись, формат и правило ревизий проверяет Rust
// (`remote_flags.rs`), здесь — только часы и расписание: окно получает `{revision, expires_at, off: {имя: until}}` и
// считает «выключено» по текущему времени. Функция выключена, пока now < expires_at, флаг есть и now < until;
// иначе работает как обычно. Настройку пользователя флаг не трогает: он только ограничивает доступное.
// Запросы — при запуске и не чаще раза в 30 минут; в офлайн-режиме не уходит ни одного.
import { untrack } from 'svelte'
import { invoke } from '@tauri-apps/api/core'
import { offline } from './offline.svelte'
import { isTauri } from './tauri'

/** Что отдаёт Rust: только известные имена, выключенные на Windows. */
export type RemoteFlagsState = { revision: number; expires_at: number; off: Record<string, number> }

export type RemoteFlagsDriver = {
  now(): number
  offline(): boolean
  /** Сохранённое, без сети (`remote_flags_state`). */
  state(): Promise<unknown>
  /** Запрос к серверу (`remote_flags_refresh`); бросает при сбое, состояние тогда прежнее. */
  refresh(): Promise<unknown>
}

/** Не чаще одного запроса за это время (кроме первого после запуска). */
export const REFRESH_EVERY_MS = 30 * 60_000
/** `setTimeout` не держит больше ~24.8 суток: дальше ждём кусками. */
const MAX_TIMER_MS = 2 ** 31 - 1

const EMPTY: RemoteFlagsState = { revision: 0, expires_at: 0, off: {} }

const isTime = (v: unknown): v is number => typeof v === 'number' && Number.isFinite(v) && v >= 0

/** Ответ Rust перед использованием: чужая форма — пустое состояние. */
export function normalizeState(raw: unknown): RemoteFlagsState {
  if (!raw || typeof raw !== 'object') return EMPTY
  const r = raw as Record<string, unknown>
  if (!isTime(r.revision) || !isTime(r.expires_at) || !r.off || typeof r.off !== 'object') return EMPTY
  const off: Record<string, number> = {}
  for (const [name, until] of Object.entries(r.off as Record<string, unknown>)) if (isTime(until)) off[name] = until
  return { revision: r.revision, expires_at: r.expires_at, off }
}

/** Ровно правило из документа: документ не просрочен, флаг есть и его срок не вышел. */
export function isOff(state: RemoteFlagsState, name: string, now: number): boolean {
  const until = Object.hasOwn(state.off, name) ? state.off[name] : undefined
  return until !== undefined && now < state.expires_at && now < until
}

/** Ближайший момент, когда ответ `isOff` может измениться (позже `now`); нечего ждать — `null`. */
export function nextChange(state: RemoteFlagsState, now: number): number | null {
  const next = [state.expires_at, ...Object.values(state.off)].filter((at) => at > now)
  return next.length ? Math.min(...next) : null
}

export class RemoteFlags {
  private state = $state<RemoteFlagsState>(EMPTY)
  /** Тик часов: подписывает `off()` на пересчёт, когда подходит срок. Само время берётся из `driver.now()`. */
  private tick = $state(0)
  private lastAttempt: number | null = null
  private inFlight = false
  private started = false
  private timer: ReturnType<typeof setTimeout> | null = null
  private poll: ReturnType<typeof setInterval> | null = null

  constructor(private readonly driver: RemoteFlagsDriver) {}

  /** Функция `name` сейчас выключена дистанционно. Реактивно: пересчитывается, когда наступает `until` или `expires_at`. */
  off(name: string): boolean {
    void this.tick
    return isOff(this.state, name, this.driver.now())
  }

  /** Сохранённое состояние, затем запрос при запуске и раз в 30 минут. Повторный вызов ничего не делает. */
  async start(): Promise<void> {
    if (this.started) return
    this.started = true
    try {
      this.apply(await this.driver.state())
    } catch (e) {
      console.warn('флаги функций: сохранённое состояние не прочитано', e)
    }
    this.poll = setInterval(() => void this.refresh(), REFRESH_EVERY_MS)
    await this.refresh()
  }

  /** Сеть или режим «онлайн» вернулись: если пора — спросить сервер. */
  async notifyOnline(): Promise<void> {
    if (this.started) await this.refresh()
  }

  stop() {
    this.started = false
    if (this.timer) clearTimeout(this.timer)
    if (this.poll) clearInterval(this.poll)
    this.timer = this.poll = null
  }

  /** Запрос не чаще раза в 30 минут, не параллельно и никогда в офлайне. Сбой оставляет состояние прежним. */
  private async refresh(): Promise<void> {
    if (this.driver.offline() || this.inFlight) return
    const now = this.driver.now()
    if (this.lastAttempt !== null && now >= this.lastAttempt && now - this.lastAttempt < REFRESH_EVERY_MS) return
    this.lastAttempt = now
    this.inFlight = true
    try {
      this.apply(await this.driver.refresh())
    } catch (e) {
      console.warn('флаги функций: не обновились', e)
    } finally {
      this.inFlight = false
    }
  }

  private apply(raw: unknown) {
    this.state = normalizeState(raw)
    this.arm()
  }

  /** Один таймер на ближайший срок: сработал — функции пересчитываются и ставится следующий. */
  private arm() {
    if (this.timer) clearTimeout(this.timer)
    this.timer = null
    this.tick++
    const at = nextChange(this.state, this.driver.now())
    if (at === null) return
    const delay = Math.min(Math.max(at - this.driver.now(), 1), MAX_TIMER_MS)
    this.timer = setTimeout(() => this.arm(), delay)
  }
}

export const remoteFlags = new RemoteFlags({
  now: () => Date.now(),
  offline: () => offline.on,
  state: () => invoke('remote_flags_state'),
  refresh: () => invoke('remote_flags_refresh'),
})

let wired = false

/** Одна точка запуска в `App.svelte`. Вне Tauri (браузерный dev) флагов нет. */
export function initRemoteFlags() {
  if (wired || !isTauri) return
  wired = true
  $effect.root(() => {
    // офлайн выключили — запрос, если с прошлого прошло 30 минут (или его ещё не было)
    $effect(() => {
      if (offline.on) return
      untrack(() => void remoteFlags.notifyOnline())
    })
  })
  void remoteFlags.start()
}
