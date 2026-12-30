// Поток первого запуска на ПК (docs/ONBOARDING.md, Э2): шаг 1 «аккаунт», шаг 2 «первый сервис». Кому и что
// показывать, решает только `onboarding-core.ts` (`startStep`); здесь — состояние потока: на каком шаге мы,
// аккаунт создан в этом потоке или нет, какие сервисы подключены. Подсказки (шаг 3, Э3, `Tips.svelte`) берут отсюда
// `phase` (`tips` / `tipsOffer`), `pickTip` и `advanceTip` (порядок и пропуск невидимых — `nextTip` из ядра),
// `acceptOffer` / `declineOffer`, `finish` («Пропустить всё») и `showTipsAgain` («О приложении»).
import { account } from './account.svelte'
import { api, onServicesChanged, type ServiceStatus, type ServicesStatus } from './api'
import { offline } from './offline.svelte'
import {
  ONBOARDING_DONE_KEY,
  ONBOARDING_TIPS_KEY,
  markSeen,
  nextTip,
  parseSeenTips,
  skipAll,
  startStep,
  canContinueFromService,
  type StartInput,
  type StartStep,
  type TipId,
} from './onboarding-core'
import { settings } from './settings.svelte'
import { firstArtists } from './first-artists.svelte'
import { ACCOUNT_SERVICES, statusOf, type ServiceInfo } from './services'

/** Где поток сейчас. `loading` — вошли, но ещё не знаем, сколько сервисов подключено: ничего не рисуем. */
export type OnboardingPhase = StartStep | 'loading'

/** Шаги, которые рисует поток (Э2). Остальное — подсказки, их рисует Э3. */
export type ScreenStep = 'account' | 'service'

type Held = 'service' | 'tipsOffer' | 'tips'

/** Сколько ждём первый синк после входа: входы с других устройств приезжают после него. Дольше — показываем карточки. */
export const SYNC_WAIT_MS = 8000

/** Дождаться, пока синк закончится (он не падает) или выйдет срок. */
async function settled(sync: Promise<void>, ms: number): Promise<void> {
  let timer: ReturnType<typeof setTimeout> | undefined
  const timeout = new Promise<void>((resolve) => {
    timer = setTimeout(resolve, ms)
  })
  try {
    await Promise.race([sync, timeout])
  } finally {
    clearTimeout(timer)
  }
}

/** Номер точки в полоске прогресса: шаг 1 — аккаунт, шаг 2 — сервис, шаг 3 — подсказки. */
export const PROGRESS_STEPS = 3
export const STEP_INDEX: Readonly<Record<ScreenStep, number>> = Object.freeze({ account: 0, service: 1 })

class Onboarding {
  /** Шаг, выбранный при первом чтении статуса сервисов: дальше его меняет только человек (`next`), а не число подключённых. */
  private held = $state<Held | null>(null)
  /** Аккаунт создан в этом потоке (`register`): весь поток, а не «показать, что где?». */
  private createdHere = $state(false)
  /** Первый статус сервисов прочитан, шаг выбран. */
  private decided = $state(false)
  /** Идёт повтор подсказок из «О приложении»: `done` на диске не трогаем, а потоку считаем его снятым — только в памяти. */
  private replay = $state(false)
  /** Номер «жизни» потока: выход из аккаунта обнуляет состояние, а ждущий ответа `refresh` его не трогает. */
  private epoch = 0
  private serial = 0
  private accepted = 0
  private readonly edits = new Map<ServiceInfo['key'], { serial: number, value: ServiceStatus }>()
  /** Статус из `services_status` (вход, отключение и синк входов обновляют его). */
  status = $state<ServicesStatus | null>(null)

  get done(): boolean {
    return settings.get(ONBOARDING_DONE_KEY) === true
  }

  /** Поток этому входу не нужен: пройден на устройстве, а аккаунт не новый (новый получает весь поток). */
  get closed(): boolean {
    return this.done && !this.createdHere
  }

  /** Какие подсказки уже видел. Мусор в настройке — пустой список. */
  get seenTips(): string[] {
    const raw: unknown = settings.get(ONBOARDING_TIPS_KEY)
    if (typeof raw === 'string') return parseSeenTips(raw)
    return Array.isArray(raw) ? parseSeenTips(JSON.stringify(raw)) : []
  }

  get isNewAccount(): boolean {
    return this.createdHere
  }

  /** Подключённые сервисы из реестра, в порядке реестра. */
  get connected(): ServiceInfo[] {
    return ACCOUNT_SERVICES.filter((s) => statusOf(this.status, s)?.connected === true)
  }

  /** Сколько подключено; `null` — статус ещё не читали. */
  get connectedCount(): number | null {
    return this.status ? this.connected.length : null
  }

  get canContinue(): boolean {
    return canContinueFromService(this.connectedCount ?? 0)
  }

  private startInput(): StartInput {
    return {
      signedIn: account.signedIn,
      // account_status reads local identity before filling server. Do not flash the welcome for a restored session.
      serverEnabled: account.identityReady && !!account.server,
      isNewAccount: this.createdHere,
      connectedServices: this.connectedCount ?? 0,
      done: this.done && !this.replay,
      offline: offline.on,
    }
  }

  get phase(): OnboardingPhase {
    const step = startStep(this.startInput())
    if (!account.signedIn || step === 'none') return step
    if (!this.decided) return 'loading'
    return this.held ?? 'none'
  }

  /** Шаг, который сейчас на экране; `null` — поток ничего не рисует (подсказки Э3 рисуются отдельно). */
  get screen(): ScreenStep | null {
    const p = this.phase
    return p === 'account' || p === 'service' ? p : null
  }

  /** Регистрация внутри потока: флаг «новый аккаунт» ставится до запроса, иначе шаг выберется раньше, чем сюда дойдёт ответ. */
  async register(login: string, password: string): Promise<void> {
    this.createdHere = true
    try {
      await account.register(login, password)
    } catch (e) {
      this.createdHere = false
      throw e
    }
  }

  /**
   * Прочитать статус сервисов. Первый удачный ответ выбирает шаг потока (`startStep`). Вошли в уже существующий
   * аккаунт и сервисов нет — входы с других устройств приедут после первого синка: ждём его (≤ `SYNC_WAIT_MS`) и
   * читаем статус ещё раз, чтобы не показать «Подключи сервис» человеку, у которого всё уже подключено.
   */
  async refresh(): Promise<void> {
    if (this.decided && this.done) return
    const epoch = this.epoch
    const first = await this.readStatus()
    if (epoch !== this.epoch) return
    if (first === 'failed' && !this.createdHere) return
    if (!this.decided && !this.createdHere && this.connected.length === 0 && account.firstSync) {
      await settled(account.firstSync, SYNC_WAIT_MS)
      if (epoch !== this.epoch) return
      await this.readStatus()
    }
    if (epoch !== this.epoch) return
    this.decide()
  }

  private async readStatus(): Promise<'ok' | 'failed'> {
    const epoch = this.epoch
    const request = ++this.serial
    try {
      const status = await api.servicesStatus()
      if (epoch === this.epoch && request > this.accepted) {
        // Карточка могла завершить вход или отключение во время чтения остальных сервисов.
        const merged = { ...status }
        for (const [key, edit] of this.edits) {
          if (edit.serial > request) Object.assign(merged, { [key]: edit.value })
          else this.edits.delete(key)
        }
        this.status = merged
        this.accepted = request
      }
      return 'ok'
    } catch (e) {
      // новому аккаунту сервисов заведомо нет — `refresh` не пропускает шаг 2 из-за сбоя чтения
      console.warn('первый запуск: статус сервисов не прочитался', e)
      return 'failed'
    }
  }

  /** Один сервис вошёл, отключился или обновил ключи (карточка шага 2). */
  update(info: ServiceInfo, next: ServiceStatus): void {
    this.edits.set(info.key, { serial: ++this.serial, value: next })
    this.status = { ...(this.status as ServicesStatus), [info.key]: next }
  }

  private decide(): void {
    if (this.decided) return
    this.decided = true
    const step = startStep(this.startInput())
    if (step === 'service' || step === 'tips' || step === 'tipsOffer') this.held = step
  }

  /** «Дальше» на шаге 2: новый аккаунт — подсказки сразу, старый — сначала предложение. */
  next(): void {
    if (this.held !== 'service' || !this.canContinue) return
    firstArtists.request()
    this.held = this.createdHere ? 'tips' : 'tipsOffer'
  }

  /** «Позже» на шаге 2 (не новый аккаунт): закрыть поток до следующего запуска, `done` не ставим. */
  postpone(): void {
    if (this.held !== 'service' || this.createdHere) return
    this.held = null
  }

  /** Поток пройден или пропущен: больше не показывать. */
  finish(explicitSkip = false): void {
    if (explicitSkip && !this.replay) firstArtists.skipForAccount()
    settings.set(ONBOARDING_DONE_KEY, skipAll())
    this.replay = false
    this.held = null
  }

  markTipSeen(id: string): void {
    settings.set(ONBOARDING_TIPS_KEY, JSON.stringify(markSeen(this.seenTips, id)))
  }

  /** Подсказки идут прямо сейчас (шаг 3). */
  get tipsOn(): boolean {
    return this.phase === 'tips'
  }

  /** Старому аккаунту показано «Показать, что где?» (ждёт ответа). */
  get offerOn(): boolean {
    return this.phase === 'tipsOffer'
  }

  /** «Показать» на предложении: подсказки начинаются. */
  acceptOffer(): void {
    if (this.held === 'tipsOffer') this.held = 'tips'
  }

  /** «Не надо» на предложении: поток считается пройденным. */
  declineOffer(): void {
    if (this.held === 'tipsOffer') this.finish()
  }

  /** Следующая не показанная подсказка, чей элемент сейчас на экране; `null` — показывать нечего. */
  pickTip(visible: (id: TipId) => boolean): TipId | null {
    return nextTip(this.seenTips, visible)
  }

  /** «Дальше»: подсказка показана. Дальше показывать нечего (остальные скрыты или кончились) — поток пройден. */
  advanceTip(id: TipId, visible: (id: TipId) => boolean): void {
    if (this.held !== 'tips') return
    this.markTipSeen(id)
    if (this.pickTip(visible) === null) this.finish()
  }

  /** Можно ли запустить подсказки (вошёл и не офлайн-режим: правило ядра `startStep`). */
  get canShowTipsAgain(): boolean {
    return account.signedIn && !offline.on
  }

  /**
   * «Показать подсказки снова» в «О приложении»: забыть показанные, начать сразу. Повтор держится в памяти
   * (`replay`, `held`), `done` на диске остаётся: закрыли окно посреди повтора — следующий запуск не вернёт плашку.
   */
  showTipsAgain(): void {
    if (!this.canShowTipsAgain) return
    settings.set(ONBOARDING_TIPS_KEY, '[]')
    this.replay = true
    this.decided = true
    this.held = 'tips'
  }

  /** Выход из аккаунта, отозванная сессия или бан: следующий вход решает заново. */
  reset(): void {
    this.epoch += 1
    this.edits.clear()
    this.replay = false
    this.held = null
    this.createdHere = false
    this.decided = false
    this.status = null
  }

  /** Подписки потока: выход из аккаунта и входы, пришедшие с другого устройства. Возвращает отписку. */
  start(): () => void {
    const offSignedOut = account.onSignedOut(() => this.reset())
    const offServices = onServicesChanged(() => {
      if (account.signedIn && !this.closed) void this.refresh()
    })
    return () => {
      offSignedOut()
      offServices()
    }
  }
}

export const onboarding = new Onboarding()
