// Добровольная статистика запусков (API.md §5ж): связка службы `reliability-service.ts` с Tauri, настройками и офлайн-режимом.
// Наблюдение начинается по согласию `system.reliability_consent` (настройки загружены) и только в сборке с номером CI
// (локальная — без номера, ничего не собирает); вход и офлайн-режим на старт не влияют, как на iPhone и Android.
// Согласие выключили — очередь и маркер стираются сразу. Вход и онлайн проверяются только перед отправкой: она идёт
// через `invoke` (общий клиент в Rust) после старта, раз в час и когда вход или сеть появились позже. Отдельно от суточной сводки Sonar Mix (`telemetry.svelte.ts`).
import { untrack } from 'svelte'
import { invoke } from '@tauri-apps/api/core'
import { getVersion } from '@tauri-apps/api/app'
import { settings } from './settings.svelte'
import { account } from './account.svelte'
import { offline } from './offline.svelte'
import { updateChannel } from './beta'
import { stripBuild } from './update-core'
import { isTauri } from './tauri'
import { api } from './api'
import { ReliabilityService, type LaunchMetadata, type PreviousLaunch, type ReliabilityDriver, type SendResult } from './reliability-service'

const CONSENT = 'system.reliability_consent'
const QUEUE = 'system.reliability_queue'
const HOUR_MS = 3_600_000

type Context = { build_id: string | null; os_major: number }

class Reliability {
  private started = false
  private timer: ReturnType<typeof setInterval> | null = null
  private service: ReliabilityService | null = null
  /** После стирания значение настройки в памяти устарело (запись идёт мимо `settings`): очередь начинаем пустой. */
  private wiped = false

  private get consent(): boolean {
    return settings.loaded && !settings.loadFailed && settings.get(CONSENT) === true
  }

  private driver(): ReliabilityDriver {
    return {
      now: () => Date.now(),
      uuid: () => crypto.randomUUID(),
      consent: () => this.consent,
      online: () => account.signedIn && !offline.on,
      save: (value) => api.setSetting(QUEUE, value),
      send: (body) => invoke<SendResult>('account_launch_telemetry', { body }),
      begin: (observationId, startedAt) => invoke<void>('reliability_begin', { observationId, startedAt }),
    }
  }

  /** Одна точка запуска в `App.svelte`: сама ждёт настройки и согласие, наблюдение начинает один раз за процесс. */
  init() {
    if (this.started || !isTauri) return
    this.started = true
    this.service = new ReliabilityService(this.driver())
    $effect.root(() => {
      const loaded = $derived(settings.loaded && !settings.loadFailed)
      const consent = $derived(loaded && settings.get(CONSENT) === true)
      const canSend = $derived(account.signedIn && !offline.on)
      let begun = false
      let wasOn = false
      // согласие выключили — очередь стирается сразу (и на запуске, если что-то лежит); включат снова — новое наблюдение
      $effect(() => {
        if (!loaded) return
        const on = consent
        untrack(() => {
          const wipe = !on && (wasOn || Boolean(settings.get(QUEUE)))
          wasOn = on
          if (!wipe) return
          begun = false
          this.wiped = true
          void this.service?.clear().catch((e) => console.warn('статистика запусков: очередь не стёрта', e))
          void invoke<void>('reliability_clear').catch((e) => console.warn('статистика запусков: маркер не стёрт', e))
        })
      })
      $effect(() => {
        if (!consent) return
        untrack(() => {
          if (begun) return
          begun = true
          void this.begin().catch((e) => console.warn('статистика запусков: старт не записан', e))
        })
      })
      // вход или сеть появились позже старта — просто отправляем очередь (до старта служба ничего не шлёт)
      $effect(() => {
        if (!canSend) return
        untrack(() => void this.flush())
      })
    })
    this.timer = setInterval(() => void this.flush(), HOUR_MS)
  }

  private async begin() {
    const context = await invoke<Context>('reliability_context')
    const previous = context.build_id ? await invoke<PreviousLaunch | null>('reliability_previous') : null
    const metadata = await this.metadata(context)
    const raw = this.wiped ? '' : String(settings.get(QUEUE) ?? '')
    await this.service?.start(raw, metadata, previous)
    await this.flush()
  }

  private async metadata(context: Context): Promise<LaunchMetadata | null> {
    if (!context.build_id) return null
    const version = stripBuild(await getVersion())
    const channel = updateChannel(settings.get('update.channel'), account.user)
    return { app_version: version, build_id: context.build_id, channel, os_major: context.os_major }
  }

  async flush() {
    try {
      await this.service?.flush()
    } catch (e) {
      // 429, 5xx, сеть: события остаются, повтор через час
      console.warn('статистика запусков: отправка не удалась', e)
    }
  }
}

export const reliability = new Reliability()
