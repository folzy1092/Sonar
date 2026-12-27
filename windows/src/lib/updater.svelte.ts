// Автообновление (ROADMAP W6, каналы — docs/UPDATE_CHANNELS.md). «Для всех» и «Бета» — сервер Sonar (Rust
// `update_commands.rs`: подписанная лента, сборки выпускает владелец в админке); перед каждой проверкой беты права
// перечитываются из `/me`. «Только мне» (`dev`) получает только выбранную владельцем сборку с сервера Sonar.
// Подпись Tauri проверяется ключом из tauri.conf.json, установщик NSIS ставится поверх.
// Проверка — при запуске и раз в 6 ч (`update.auto_check`), скачивание в фоне — `update.auto_download`. Найденное
// обновление показывает app/UpdatePopup.svelte.
import { untrack } from 'svelte'
import { getVersion } from '@tauri-apps/api/app'
import { relaunch } from '@tauri-apps/plugin-process'
import { isTauri } from './tauri'
import { settings } from './settings.svelte'
import { lang, t } from './i18n.svelte'
import { offline } from './offline.svelte'
import { Channel, invoke } from '@tauri-apps/api/core'
import { sonarProbe } from './sonar-probe'
import { SONAR_TRANSPORT, SONAR_SERVER_ERROR } from './sonar-connection'
import { account } from './account.svelte'
import { allowedChannels, channelSource, knownRights, updateChannel, type Channel as BuildChannel } from './beta'
import { releaseChanges, CHANGE_KINDS, displayGroups, whatsNew, stripBuild, compareVersions, humanUpdateError, needsNewDecision, isBeta, parseChangelog, parseServerHistory, releaseNotes, type ChangelogEntry } from './update-core'

export type UpdatePhase = 'idle' | 'checking' | 'none' | 'available' | 'downloading' | 'ready' | 'installing' | 'error'

const CHANGELOG_URL = 'https://raw.githubusercontent.com/folzy1092/Sonar/main/updates/changelog.json'
const EVERY = 6 * 3_600_000
const FIRST_DELAY = 8_000
/** Как часто мегабайты и полоса в карточке обновляются при скачивании, мс. */
const PROGRESS_EVERY = 150
/** Страховка, чтобы «Проверяю…» не висело никогда. */
const SERVER_CHECK_TIMEOUT = 60_000
const ME_TIMEOUT = 20_000
const BETA_UNREACHABLE = 'update:beta_unreachable: Unable to verify beta access'

class Updater {
  phase = $state<UpdatePhase>('idle')
  current = $state('0.1.0')
  releaseVersion = $state('')
  get version() { return stripBuild(this.releaseVersion) }
  date = $state('')
  private rangeText = $state<string | null>(null)
  private cachedNotes = $state<string[]>([])
  get notes() { return this.routeAllowed() ? this.cachedNotes : [] }
  get hasRangeNotes() { return this.rangeText !== null }
  got = $state(0)
  total = $state<number | null>(null)
  error = $state('')
  checkedAt = $state<number | null>(null)
  changelog = $state<ChangelogEntry[] | null>(null)
  private historyCacheKey = $state('')
  private historyRequest = $state.raw<{ key: string } | null>(null)
  get historyKey() {
    return JSON.stringify([account.signedIn ? account.user?.id : null, selectedChannel(), reviewedAccount(), lang()])
  }
  get historyAllowed() {
    return !offline.on && !reviewedAccount() && selectedChannel() !== 'dev'
  }
  get historyPending() {
    return this.historyAllowed && this.historyRequest?.key === this.historyKey
  }
  get historyEntries() {
    const hiddenOffline = offline.on && selectedChannel() !== 'release'
    return !hiddenOffline && this.historyCacheKey === this.historyKey ? this.changelog ?? [] : []
  }
  get detailSections() {
    if (this.rangeText !== null) {
      const lines = this.routeAllowed() ? releaseChanges(this.rangeText) : []
      return displayGroups(CHANGE_KINDS.map(kind => ({ kind, items: lines.filter(line => line.kind === kind).map(line => line.text) })))
    }
    return displayGroups(whatsNew(this.historyEntries, this.current, this.version, this.notes))
  }
  /** Всплывашка «Доступно обновление»: показывается сама, закрывается только кликом. */
  popup = $state(false)
  /** Обязательное обновление (версия ниже `minimum_version` сервера): без «Позже», скачивается само. */
  mandatory = $state(false)
  /** Выбрана бета, а у аккаунта её нет: проверен релиз «Для всех», и интерфейс так и пишет. */
  notice = $state<'beta_denied' | null>(null)
  /** Откуда последняя проверка: скачивание и установка идут тем же путём и с тем же каналом. */
  private route = $state.raw<Route | null>(null)
  /** Версия, которую пользователь отложил кнопкой «Позже» — всплывашка про неё больше не выскочит. */
  private snoozed = ''
  private failedAt: 'check' | 'download' | 'install' = 'check'
  private hasUpdate = false
  private timer: ReturnType<typeof setInterval> | null = null
  private started = false
  private sourceEpoch = 0
  private checkId = 0
  /** Сколько байт реально пришло; в `got` (его читает интерфейс) попадает не чаще раза в `PROGRESS_EVERY`. */
  private received = 0
  private shownAt = 0

  get progress() {
    return this.total ? Math.min(1, this.got / this.total) : 0
  }

  get busy() {
    return this.phase === 'checking' || this.phase === 'downloading' || this.phase === 'installing'
  }

  init() {
    if (this.started) return
    this.started = true
    $effect.root(() => {
      let previous: string | null = null
      $effect(() => {
        const scope = JSON.stringify([account.signedIn && account.user?.id, reviewedAccount(), settings.get('update.channel')])
        if ((previous !== null && previous !== scope) || !this.routeAllowed()) untrack(() => this.clearChoice())
        previous = scope
      })
    })
    if (isTauri) void getVersion().then((v) => (this.current = v)).catch(() => {})
    setTimeout(() => void this.auto(), FIRST_DELAY)
    this.timer = setInterval(() => void this.auto(), EVERY)
  }

  private async auto() {
    await settings.load()
    if (offline.on || !settings.get('update.auto_check') || this.busy || this.phase === 'ready') return
    await this.check(true)
  }

  /** `silent` — фоновая проверка: ошибки сети не показываем, нашли — всплывашка. */
  async check(silent = false) {
    if (this.busy) return
    // офлайн: ни запроса — плагин обновлений ходит в сеть своим клиентом, мимо ворот Rust
    if (offline.on) {
      if (!silent) {
        this.phase = 'error'
        this.failedAt = 'check'
        this.error = t('Нет доступа к сети: включён офлайн-режим')
      }
      return
    }
    const epoch = this.sourceEpoch
    const scope = reviewedAccount()
    const user = account.user?.id ?? null
    const checkId = ++this.checkId
    this.route = null
    this.rangeText = null
    this.cachedNotes = []
    this.phase = 'checking'
    // For an explicit update check, diagnose in parallel. Never gate or delay an update on Google.
    const diagnostic = isTauri && !silent ? sonarProbe(true) : null
    this.error = ''
    this.notice = null
    try {
      const r = isTauri ? await route() : null
      if (epoch !== this.sourceEpoch) return
      if (scope !== reviewedAccount() || user !== (account.user?.id ?? null)) { this.clearChoice(); return }
      this.route = r
      this.notice = r?.notice ?? null
      const u = await find(r)
      if (epoch !== this.sourceEpoch) return
      if (scope !== reviewedAccount() || user !== (account.user?.id ?? null)) { this.clearChoice(); return }
      this.checkedAt = Date.now()
      if (!u) {
        this.hasUpdate = false
        this.phase = 'none'
        return
      }
      this.hasUpdate = isTauri
      this.releaseVersion = u.version
      this.date = u.date
      this.rangeText = u.rangeText ?? null
      this.cachedNotes = u.notes
      this.mandatory = u.mandatory
      this.phase = 'available'
      if (settings.get('update.auto_download') || this.mandatory) await this.download()
      if (epoch !== this.sourceEpoch) return
      const shown = this.mandatory || (silent && this.releaseVersion !== this.snoozed)
      if (shown && (this.phase === 'available' || this.phase === 'ready')) this.popup = true
    } catch (e) {
      if (epoch !== this.sourceEpoch) return
      this.phase = silent ? 'idle' : 'error'
      this.failedAt = 'check'
      this.error = humanUpdateError(e)
      // No request replay. Never turn auth, HTTP, signature or an absent release into a VPN problem.
      if (!silent && diagnostic && (String(e).includes('Update check timed out') || e === SONAR_TRANSPORT)) {
        const original = this.error
        const issue = await diagnostic
        if (issue && !offline.on && checkId === this.checkId && epoch === this.sourceEpoch && this.phase === 'error' && this.error === original) this.error = t(issue)
      }
    }
  }

  async download() {
    if (this.phase !== 'available' && this.phase !== 'error') return
    if (offline.on) return void this.check()
    if (!this.hasUpdate && isTauri) return void this.check()
    const epoch = this.sourceEpoch
    this.phase = 'downloading'
    this.got = 0
    this.received = 0
    this.shownAt = 0
    this.total = null
    try {
      if (this.hasUpdate) {
        const onProgress = new Channel<DownloadProgress>()
        onProgress.onmessage = (e) => {
          if (epoch !== this.sourceEpoch) return
          if (e.event === 'Started') this.total = e.data.contentLength ?? null
          else if (e.event === 'Progress') this.onProgress(e.data.chunkLength)
        }
        await invoke('signed_update_download', { ...this.context(), onProgress })
        this.got = this.received
      } else await fakeDownload(this)
      if (epoch !== this.sourceEpoch) return
      this.phase = 'ready'
    } catch (e) {
      if (epoch !== this.sourceEpoch) return
      this.phase = 'error'
      this.failedAt = needsNewDecision(e) ? 'check' : 'download'
      this.error = humanUpdateError(e)
    }
  }

  /** Чанки приходят сотнями в секунду — каждый тик перерисовывал карточку и она мерцала. Цифры обновляем не чаще
   *  раза в `PROGRESS_EVERY`, остальное (версия, заметки, кнопки) прогресс не трогает вовсе. */
  private onProgress(chunk: number) {
    this.received += chunk
    const now = Date.now()
    if (now - this.shownAt < PROGRESS_EVERY) return
    this.shownAt = now
    this.got = this.received
  }

  /** Ставит скачанное: установщик NSIS в тихом режиме закрывает Sonar и запускает новую версию. */
  async install() {
    if (this.phase !== 'ready') return
    // нечего ставить (превью в браузере, скачивание было «ненастоящим») — остаёмся в «скачано», а не вечное «Устанавливаю…»
    if (!this.hasUpdate) return
    const epoch = this.sourceEpoch
    this.phase = 'installing'
    try {
      await invoke('signed_update_install', this.context())
      if (epoch === this.sourceEpoch) await relaunch()
    } catch (e) {
      if (epoch !== this.sourceEpoch) return
      // установщик не запустился — скачанный файл уже не годится, качаем заново
      this.phase = 'error'
      this.failedAt = needsNewDecision(e) ? 'check' : 'download'
      this.error = humanUpdateError(e)
    }
  }

  /** Канал и аккаунт для сервера: те, с которыми проверяли (до первой проверки — из настроек). */
  clearChoice() {
    this.sourceEpoch++
    this.route = null
    this.popup = false
    this.hasUpdate = false
    this.phase = 'idle'
    this.releaseVersion = ''
    this.changelog = null
    this.historyCacheKey = ''
    this.historyRequest = null
    this.rangeText = null
    this.cachedNotes = []
    this.notice = null
    this.mandatory = false
  }

  private routeAllowed() {
    const route = this.route
    if (!route || route.channel === 'release') return true
    if (!account.signedIn) return false
    return route.source === 'reviewed' ? reviewedAccount() !== null : selectedChannel() === route.channel
  }

  private context() {
    if (!this.routeAllowed()) throw new Error('update:scope: feed rights changed')
    const reviewed = reviewedAccount() !== null
    if (this.route && (this.route.source === 'reviewed') !== reviewed) throw new Error('update:scope: feed choice changed')
    return this.route ? { channel: this.route.channel, accountId: account.user?.id ?? null, reviewed } : updateContext()
  }

  /** После ошибки: сорвалось скачивание — качаем заново, иначе проверяем ещё раз. */
  retry() {
    return this.failedAt === 'download' ? this.download() : this.check()
  }

  later() {
    if (this.mandatory) return
    this.snoozed = this.releaseVersion
    this.popup = false
  }

  async loadChangelog() {
    const key = this.historyKey
    if (!this.historyAllowed || this.historyPending || (this.historyCacheKey === key && this.changelog)) return
    const channel = selectedChannel()
    const request = { key }
    this.historyRequest = request
    const stillCurrent = () => this.historyRequest === request && this.historyAllowed && this.historyKey === key
    const storeHistory = (history: ChangelogEntry[]) => {
      if (!stillCurrent()) return
      this.historyCacheKey = key
      this.changelog = history
    }
    try {
      // Не смешиваем приватную историю со стабильной при отказе сервера.
      const fromServer = await withTimeout(serverHistory(channel), 10_000, 'update history timeout').catch(() => null)
      if (!stillCurrent()) return
      if (fromServer || channel !== 'release') {
        storeHistory(fromServer ?? [])
        return
      }
      const signal = AbortSignal.timeout(10_000)
      // Offline fallback is the editorial archive, not CI commit text from GitHub release bodies.
      const res = await fetch(CHANGELOG_URL, { cache: 'no-store', signal })
      storeHistory(res.ok ? parseChangelog(await res.json()) : [])
    } catch {
      storeHistory([])
    } finally {
      if (this.historyRequest === request) this.historyRequest = null
    }
  }

  destroy() {
    if (this.timer) clearInterval(this.timer)
  }
}

interface Found {
  version: string
  date: string
  notes: string[]
  rangeText?: string
  mandatory: boolean
}

type DownloadProgress =
  | { event: 'Started'; data: { contentLength?: number } }
  | { event: 'Progress'; data: { chunkLength: number } }

type Details = { version: string; date: string; notes: string | null; has_range_notes?: boolean; mandatory: boolean; pinned: boolean }

/** Серверная лента выбранного канала; dev выбирается только владельцем. */
export interface Route {
  source: 'selected' | 'server' | 'reviewed'
  channel: BuildChannel
  notice: 'beta_denied' | null
}

/** Local preference is not a tester right; only the same signed-in account on this computer can use it. */
export function reviewedAccount(): string | null {
  const id = account.signedIn ? account.user?.id : null
  return id && settings.get('update.reviewed_account') === id ? id : null
}

export async function offersReviewedBeta(): Promise<boolean> {
  const id = account.user?.id
  if (!isTauri || !id || !account.signedIn || offline.on) return false
  const allowed = await withTimeout(invoke<boolean>('signed_update_reviewed_capability'), ME_TIMEOUT, BETA_UNREACHABLE)
  return allowed === true && account.user?.id === id && account.signedIn && !offline.on
}

export async function setReviewedBeta(on: boolean) {
  const id = account.user?.id
  if (!id || !account.signedIn || (on && !(await offersReviewedBeta()))) return false
  if (account.user?.id !== id) return false
  await settings.saveReviewedAccount(on ? id : '')
  updater.clearChoice()
  return true
}

/** Права на каналы: последний `/me`, а без него — сохранённый на устройстве список (docs/UPDATE_CHANNELS.md). */
export function channelRights() {
  return knownRights(account.user, settings.get('update.known_channels'))
}

/** Канал из настроек, не выше известных прав. */
export function selectedChannel(): BuildChannel {
  return updateChannel(settings.get('update.channel'), channelRights())
}

/** Путь проверки. Право на выбранную сборку dev сервер проверяет в отдельной подписанной ленте. Бета — свежий `/me`: нет беты —
 *  релиз «Для всех» с пометкой, сервер не ответил — ошибка (никакого тихого перехода на другой источник). */
export async function route(): Promise<Route> {
  const scoped = reviewedAccount()
  if (scoped) {
    if (!(await offersReviewedBeta())) throw new Error('update:reviewed_denied: no subscriber access')
    if (reviewedAccount() !== scoped) throw new Error('update:scope: reviewed access changed')
    return { source: 'reviewed', channel: 'beta', notice: null }
  }
  const setting = settings.get('update.channel')
  const channel = selectedChannel()
  if (channel === 'dev' && account.signedIn) return { source: channelSource(channel), channel, notice: null }
  if ((channel !== 'beta' && setting !== 'beta') || !account.signedIn) return { source: 'server', channel: 'release', notice: null }
  let user: { build_channels?: unknown } | null
  try {
    user = await withTimeout(account.reread(), ME_TIMEOUT, BETA_UNREACHABLE)
  } catch (e) {
    if (e === SONAR_TRANSPORT || e === SONAR_SERVER_ERROR) throw e
    throw new Error(BETA_UNREACHABLE)
  }
  const fresh = updateChannel(setting, user)
  if (fresh === 'dev') return { source: channelSource(fresh), channel: fresh, notice: null }
  if (fresh === 'beta' && allowedChannels(user).includes('beta')) return { source: 'server', channel: 'beta', notice: null }
  return { source: 'server', channel: 'release', notice: 'beta_denied' }
}

function withTimeout<T>(promise: Promise<T>, ms: number, message: string): Promise<T> {
  let timer: ReturnType<typeof setTimeout> | undefined
  const late = new Promise<never>((_, reject) => {
    timer = setTimeout(() => reject(new Error(message)), ms)
  })
  return Promise.race([promise, late]).finally(() => clearTimeout(timer))
}

function updateContext() {
  return {
    channel: reviewedAccount() ? 'beta' : selectedChannel(),
    accountId: account.user?.id ?? null, reviewed: reviewedAccount() !== null,
  }
}

async function find(r: Route | null): Promise<Found | null> {
  if (isTauri) {
    const context = { channel: r?.channel ?? 'release', accountId: account.user?.id ?? null, reviewed: r?.source === 'reviewed' }
    const u = await withTimeout(
      invoke<Details | null>('signed_update_check', { ...context, lang: lang() }),
      SERVER_CHECK_TIMEOUT,
      'Update check timed out',
    )
    if (!u) return null
    // пре-релизы (-beta, -rc …) — только не в канале «Для всех»; `+N` (номер сборки CI) — не пре-релиз
    if (isBeta(u.version) && context.channel === 'release' && !u.pinned) return null
    return { version: u.version, date: u.date, notes: releaseNotes(u.notes), rangeText: u.has_range_notes ? (u.notes ?? "") : undefined, mandatory: u.mandatory }
  }
  // Превью интерфейса в браузере (npm run dev): показываем пример, чтобы видеть все состояния.
  if (!import.meta.env.DEV) return null
  await new Promise((r) => setTimeout(r, 900))
  if (compareVersions('0.1.1', updater.current) <= 0) return null
  return {
    version: '0.1.1',
    date: new Date().toISOString(),
    notes: [t('Пример заметок к обновлению'), t('Видно только в превью интерфейса')],
    mandatory: false,
  }
}

/** История версий с нашего сервера (Rust-команда `update_history`: общий клиент, офлайн-ворота, вход — для беты). Весь
 *  хранимый список без `since`: тот же ответ кормит и «Историю версий», и «Что нового» (она режет по версии сама). */
async function serverHistory(channel: BuildChannel): Promise<ChangelogEntry[] | null> {
  if (!isTauri) return null
  try {
    const raw = await invoke<unknown>('update_history', { since: '', channel, lang: lang().slice(0, 2).toLowerCase() })
    return parseServerHistory(raw)
  } catch {
    return null
  }
}

async function fakeDownload(u: Updater) {
  u.total = 18 * 1_048_576
  while (u.got < u.total) {
    await new Promise((r) => setTimeout(r, 60))
    u.got = Math.min(u.total, u.got + 600_000)
  }
}

export const updater = new Updater()
