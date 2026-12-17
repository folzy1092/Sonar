// Автообновление (ROADMAP W6): `tauri-plugin-updater` читает сначала сервер Sonar
// (`/api/updates/windows/<канал>.json`, канал и язык — заголовками; сборки выпускает владелец в админке),
// нет там сборки или сервер лежит — `latest.json` релиза `windows-latest` на GitHub (подпись проверяется
// ключом из tauri.conf.json в обоих случаях), качает установщик
// NSIS и ставит его поверх. Проверка — при запуске и раз в 6 ч (`update.auto_check`), скачивание
// в фоне — `update.auto_download`. Найденное обновление показывает app/UpdatePopup.svelte.
import { getVersion } from '@tauri-apps/api/app'
import { relaunch } from '@tauri-apps/plugin-process'
import { isTauri } from './tauri'
import { settings } from './settings.svelte'
import { lang, t } from './i18n.svelte'
import { offline } from './offline.svelte'
import { Channel, invoke } from '@tauri-apps/api/core'
import { account } from './account.svelte'
import { updateChannel } from './beta'
import { stripBuild, compareVersions, isBeta, mergeReleases, parseChangelog, parseServerHistory, releaseNotes, type ChangelogEntry } from './update-core'

export type UpdatePhase = 'idle' | 'checking' | 'none' | 'available' | 'downloading' | 'ready' | 'installing' | 'error'

const CHANGELOG_URL = 'https://raw.githubusercontent.com/folzy1092/Sonar/main/updates/changelog.json'
const RELEASES_URL = 'https://api.github.com/repos/folzy1092/Sonar/releases?per_page=60'
const EVERY = 6 * 3_600_000
const FIRST_DELAY = 8_000
/** Как часто мегабайты и полоса в карточке обновляются при скачивании, мс. */
const PROGRESS_EVERY = 150

class Updater {
  phase = $state<UpdatePhase>('idle')
  current = $state('0.1.0')
  releaseVersion = $state('')
  get version() { return stripBuild(this.releaseVersion) }
  date = $state('')
  notes = $state<string[]>([])
  got = $state(0)
  total = $state<number | null>(null)
  error = $state('')
  checkedAt = $state<number | null>(null)
  changelog = $state<ChangelogEntry[] | null>(null)
  /** Всплывашка «Доступно обновление»: показывается сама, закрывается только кликом. */
  popup = $state(false)
  /** Обязательное обновление (версия ниже `minimum_version` сервера): без «Позже», скачивается само. */
  mandatory = $state(false)
  /** Версия, которую пользователь отложил кнопкой «Позже» — всплывашка про неё больше не выскочит. */
  private snoozed = ''
  private failedAt: 'check' | 'download' | 'install' = 'check'
  private hasUpdate = false
  private timer: ReturnType<typeof setInterval> | null = null
  private started = false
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
    if (isTauri) void getVersion().then((v) => (this.current = stripBuild(v))).catch(() => {})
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
    this.phase = 'checking'
    this.error = ''
    try {
      const u = await find()
      this.checkedAt = Date.now()
      if (!u) {
        this.hasUpdate = false
        this.phase = 'none'
        return
      }
      this.hasUpdate = isTauri
      this.releaseVersion = u.version
      this.date = u.date
      this.notes = u.notes
      this.mandatory = u.mandatory
      this.phase = 'available'
      if (settings.get('update.auto_download') || this.mandatory) await this.download()
      const shown = this.mandatory || (silent && this.releaseVersion !== this.snoozed)
      if (shown && (this.phase === 'available' || this.phase === 'ready')) this.popup = true
    } catch (e) {
      this.phase = silent ? 'idle' : 'error'
      this.failedAt = 'check'
      this.error = humanError(e)
    }
  }

  async download() {
    if (this.phase !== 'available' && this.phase !== 'error') return
    if (offline.on) return void this.check()
    if (!this.hasUpdate && isTauri) return void this.check()
    this.phase = 'downloading'
    this.got = 0
    this.received = 0
    this.shownAt = 0
    this.total = null
    try {
      if (this.hasUpdate) {
        const onProgress = new Channel<DownloadProgress>()
        onProgress.onmessage = (e) => {
          if (e.event === 'Started') this.total = e.data.contentLength ?? null
          else if (e.event === 'Progress') this.onProgress(e.data.chunkLength)
        }
        await invoke('signed_update_download', { ...updateContext(), onProgress })
        this.got = this.received
      } else await fakeDownload(this)
      this.phase = 'ready'
    } catch (e) {
      this.phase = 'error'
      this.failedAt = needsNewDecision(e) ? 'check' : 'download'
      this.error = humanError(e)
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
    this.phase = 'installing'
    try {
      await invoke('signed_update_install', updateContext())
      await relaunch()
    } catch (e) {
      // установщик не запустился — скачанный файл уже не годится, качаем заново
      this.phase = 'error'
      this.failedAt = needsNewDecision(e) ? 'check' : 'download'
      this.error = humanError(e)
    }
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
    if (this.changelog || offline.on) return
    try {
      // сначала наш сервер (репо закроют — GitHub пропадёт); не ответил или записей нет — прежний путь через GitHub
      const fromServer = await serverHistory()
      if (fromServer) {
        this.changelog = fromServer
        return
      }
      // changelog.json — версии с названием; релизы GitHub — все авто-патчи (0.1.42, 0.1.55 …)
      const [log, rel] = await Promise.all([
        fetch(CHANGELOG_URL, { cache: 'no-store' })
          .then((r) => (r.ok ? r.json() : []))
          .catch(() => []),
        fetch(RELEASES_URL, { cache: 'no-store', headers: { Accept: 'application/vnd.github+json' } })
          .then((r) => (r.ok ? r.json() : []))
          .catch(() => []),
      ])
      this.changelog = mergeReleases(parseChangelog(log), Array.isArray(rel) ? rel : [])
    } catch {
      this.changelog = []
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
  mandatory: boolean
}

type DownloadProgress =
  | { event: 'Started'; data: { contentLength?: number } }
  | { event: 'Progress'; data: { chunkLength: number } }

function updateContext() {
  return {
    channel: updateChannel(settings.get('update.channel'), account.user),
    accountId: account.user?.id ?? null,
  }
}

async function find(): Promise<Found | null> {
  if (isTauri) {
    const context = updateContext()
    const u = await invoke<{ version: string; date: string; notes: string | null; mandatory: boolean; pinned: boolean } | null>(
      'signed_update_check', { ...context, lang: lang() },
    )
    if (!u) return null
    // пре-релизы (-beta, -rc …) — только не в канале «Для всех»; `+N` (номер сборки CI) — не пре-релиз
    if (isBeta(u.version) && context.channel === 'release' && !u.pinned) return null
    return { version: u.version, date: u.date, notes: releaseNotes(u.notes), mandatory: u.mandatory }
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
async function serverHistory(): Promise<ChangelogEntry[] | null> {
  if (!isTauri) return null
  try {
    const channel = updateChannel(settings.get('update.channel'), account.user)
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

function humanError(e: unknown): string {
  const s = String(e instanceof Error ? e.message : e)
  if (/signature/i.test(s)) return t('Подпись обновления не сошлась — файл не установлен')
  if (/timed? ?out|timeout/i.test(s)) return t('Сервер обновлений не ответил')
  if (/network|connect|dns|error sending request/i.test(s)) return t('Нет связи с сервером обновлений')
  if (/404|not found|release json/i.test(s)) return t('Релиз ещё не опубликован')
  return s ? t(s) : t('Не удалось проверить обновления')
}

function needsNewDecision(error: unknown): boolean {
  return /expired|scope|revision|not ready|no update|account changed|session changed/i.test(String(error))
}

export const updater = new Updater()
