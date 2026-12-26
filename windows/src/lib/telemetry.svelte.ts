// Суточная сводка Sonar Mix и сведения (RELEASE_1.0 §Д): копит исходы треков Mix и переходы по локальным дням,
// раз в сутки шлёт завершённые дни на сервер. Логика (накопитель, тело, выбор дней) — `telemetry.ts`.
//
// Правила: настройка `privacy.improve_mix` выключена — ничего не копим и не шлём, накопленное стираем сразу; не вошли в
// аккаунт Sonar — не копим и не шлём; офлайн-режим — копим, но не шлём. Проверка отправки — при запуске (через полминуты
// после готовности) и раз в час. Накопитель живёт в настройке `system.telemetry` (только это устройство).
import { untrack } from 'svelte'
import { invoke } from '@tauri-apps/api/core'
import { getVersion } from '@tauri-apps/api/app'
import { api } from './api'
import { settings } from './settings.svelte'
import { privateSession } from './private-session.svelte'
import { onLibraryScopeChange } from './library-scope'
import { account } from './account.svelte'
import { offline } from './offline.svelte'
import { isTauri } from './tauri'
import {
  dayKey,
  flushStore,
  parseStore,
  rateBlend,
  recordBlend,
  recordServed,
  recordTrackEnd,
  type BlendEntry,
  type DayStore,
  type TrackInput,
  type TransitionStat,
} from './telemetry'

const KEY = 'system.telemetry'
const SAVE_DELAY_MS = 3_000
const HOUR_MS = 3_600_000
const START_DELAY_MS = 30_000

class Telemetry {
  private store: DayStore | null = null
  private saveTimer: ReturnType<typeof setTimeout> | null = null
  private startTimer: ReturnType<typeof setTimeout> | null = null
  private sending = false
  private started = false
  private version: string | null = null
  /** Запись перехода, которую потом дополняет оценка 👍/👎 (ключ — объект `BlendController.done`). */
  private entries = new WeakMap<object, { day: string; entry: BlendEntry }>()

  /** Копить можно: настройки прочитаны, настройка включена, вошли в аккаунт Sonar. */
  get collecting(): boolean {
    return !privateSession.active && settings.loaded && !settings.loadFailed && settings.get('privacy.improve_mix') && account.signedIn
  }

  /** `done` — последний доведённый переход (`player.blend.done`), как у `blendRatings.init`. */
  init(done: () => { stat: TransitionStat } | null) {
    if (this.started) return
    this.started = true
    onLibraryScopeChange(changed => {
      if (!changed) return
      if (this.saveTimer) clearTimeout(this.saveTimer)
      this.saveTimer = null
      this.generation = Symbol()
      this.store = null
      this.entries = new WeakMap()
    })
    $effect.root(() => {
      // булевы в `$derived`: эффекты ниже не просыпаются от смены посторонних настроек
      const loaded = $derived(settings.loaded && !settings.loadFailed)
      const improve = $derived(settings.get('privacy.improve_mix'))
      const ready = $derived(loaded && improve && account.signedIn && !offline.on)
      let wasOn: boolean | null = null
      // выключили настройку — накопленное стирается сразу, один раз на переход вкл → выкл; на запуске — только если что-то лежит
      $effect(() => {
        if (!loaded) return
        const on = improve
        untrack(() => {
          if (!on && (wasOn === true || (wasOn === null && settings.get(KEY)))) this.wipe()
          wasOn = on
        })
      })
      // можно слать (включено, вошли, не офлайн) — первая проверка через полминуты, дальше раз в час
      $effect(() => {
        const go = ready
        untrack(() => {
          if (this.startTimer) clearTimeout(this.startTimer)
          this.startTimer = go ? setTimeout(() => void this.flush(), START_DELAY_MS) : null
        })
      })
      $effect(() => {
        const d = done()
        if (d) untrack(() => this.blendDone(d))
      })
    })
    setInterval(() => void this.flush(), HOUR_MS)
  }

  private data(): DayStore | null {
    if (!this.collecting) return null
    this.store ??= parseStore(settings.get(KEY))
    return this.store
  }

  private today = () => dayKey(new Date())

  // Только в памяти. Строки очереди, пережившие отключение сбора, не относятся к новой сводке.
  private generation = Symbol()
  get mixGeneration() { return this.collecting ? this.generation : null }

  /** Сбор не должен ронять плеер: любая ошибка внутри — в консоль и дальше. */
  private safe(what: string, run: () => void) {
    try {
      run()
    } catch (e) {
      console.warn(`сводка для обучения: ${what} не записалось`, e)
    }
  }

  /** Трек выдан в Sonar Mix; `n` < 0 — выдача отменена. */
  mixServed(mode: string, n = 1, day = this.today()) {
    this.safe('выдача', () => {
      const store = this.data()
      if (!store) return
      recordServed(store, day, mode, n)
      this.save()
    })
  }

  /** Исход трека Sonar Mix. */
  mixEnded(i: TrackInput) {
    this.safe('исход трека', () => {
      const store = this.data()
      if (!store) return
      recordTrackEnd(store, this.today(), i)
      this.save()
    })
  }

  /** Сведение довело переход (`done`): запись в сводку. */
  blendDone(d: { stat: TransitionStat }) {
    this.addBlend(d, d.stat, false)
  }

  /** Сведение не состоялось — обычный кроссфейд (оценки у него нет, запись не запоминаем). */
  blendFallback(stat: TransitionStat) {
    this.addBlend(null, stat, true)
  }

  private addBlend(key: object | null, stat: TransitionStat, fallback: boolean) {
    this.safe('переход', () => {
      const store = this.data()
      if (!store) return
      const day = this.today()
      const entry = recordBlend(store, day, { ...stat, fallback })
      if (entry && key) this.entries.set(key, { day, entry })
      this.save()
    })
  }

  /** Оценка 👍/👎 пришла в окне 60 с — дописать в запись перехода. */
  blendRated(d: object, score: 1 | -1) {
    this.safe('оценка перехода', () => {
      const store = this.data()
      const rec = this.entries.get(d)
      if (!store || !rec) return
      if (rateBlend(store, rec.day, rec.entry, score)) this.save()
    })
  }

  /** Стереть всё накопленное (настройку выключили) и в памяти, и на диске. */
  wipe() {
    this.generation = Symbol()
    this.store = {}
    if (this.saveTimer) clearTimeout(this.saveTimer)
    this.saveTimer = null
    void api.setSetting(KEY, '').catch(() => {})
  }

  private save() {
    if (this.saveTimer) return
    this.saveTimer = setTimeout(() => {
      this.saveTimer = null
      if (!this.store) return
      void api.setSetting(KEY, JSON.stringify(this.store)).catch(() => {})
    }, SAVE_DELAY_MS)
  }

  /** Отправить завершённые дни (`flushStore`). Любая ошибка — остановиться и повторить в следующий час. */
  async flush() {
    if (this.sending || !isTauri || !this.collecting || offline.on) return
    const store = this.data()
    if (!store) return
    this.sending = true
    try {
      this.version ??= await getVersion().catch(() => '0')
      const changed = await flushStore(store, this.today(), this.version, async (body) => {
        if (this.store !== store || !this.collecting || offline.on) throw new Error('send suspended')
        await invoke<'sent' | 'dropped'>('account_telemetry', { body })
      })
      // за время запроса настройку могли выключить — стёртое не воскрешаем
      if (changed && this.store === store && this.collecting) {
        if (this.saveTimer) clearTimeout(this.saveTimer)
        this.saveTimer = null
        await api.setSetting(KEY, JSON.stringify(store)).catch(() => {})
      }
    } finally {
      this.sending = false
    }
  }
}

export const telemetry = new Telemetry()
