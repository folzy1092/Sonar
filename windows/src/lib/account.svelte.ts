// Аккаунт Sonar на ПК (API.md §1, Rust — src-tauri/src/account.rs). Сессия живёт в keyring, сюда
// приходит только `User`. Вход обязателен (решение владельца 2026-11-25), но ворота встают, только
// когда сервер отвечает: офлайн-режим и недоступный сервер пускают в Sonar как раньше.
import { invoke } from '@tauri-apps/api/core'
import { isTauri } from './tauri'
import { settings } from './settings.svelte'
import { sonarProbe } from './sonar-probe'
import { SONAR_REQUEST_FAILED, SONAR_TRANSPORT, sonarFailureKey } from './sonar-connection'
import { offline } from './offline.svelte'
import { listen } from '@tauri-apps/api/event'
import { parseBan, sessionEnded, type Ban } from './account-ban'
import { t } from './i18n.svelte'
import { expiryDelay, type ServerSubscription } from './subscription'
import { accountScopeChanged } from './library-scope'
import { clearShareCodes } from './share'
import { channelsToRemember } from './beta'
import { freeTest } from './free-test.svelte'

export interface AccountUser {
  id: string
  login: string
  username: string
  display_name: string
  number: number | null
  avatar_url: string | null
  created_at: number
  telegram: { id: number; username: string | null } | null
  has_password: boolean
  /** Sonar Deep: своя подписка или место в чужой; `limits` — сервер включил оплату и пределы. */
  subscription?: ServerSubscription | null
  /** Каналы сборок, доступные аккаунту, от старшего к младшему (сервер: dev → beta → release); нет поля — только релиз. */
  build_channels?: string[]
}

export interface AccountDevice {
  id: string
  name: string
  /** `browser` — веб-сессия сайта; незнакомое значение не ломает разбор. */
  platform: 'windows' | 'macos' | 'ios' | 'android' | 'browser' | string
  os: string | null
  app_version: string | null
  build: number | null
  created_at: number
  last_seen_at: number
  current: boolean
}

export interface TelegramStart {
  request_id: string
  link: string
  expires_at: number
}

export interface QuickLink {
  code: string
  url: string
  bot_url: string
  expires_at: number
}

/** Ключ API (API.md §7): один на аккаунт, общий с ботом. Ключа нет — `key: null`. */
export interface ApiKey {
  key: string | null
  created_at: number | null
}

export type PollStatus = 'pending' | 'approved' | 'rejected' | 'expired'

export interface LinkInfo {
  code: string
  for: { kind: 'telegram' | 'device'; name: string; platform?: string }
  created_at: number
  expires_at: number
}

/** Завершать другие сессии — только когда своя старше суток (правило сервера, `session_too_new`). */
export const REVOKE_DELAY_MS = 24 * 3600_000

export function canRevokeOthers(devices: AccountDevice[], now = Date.now()): boolean {
  const me = devices.find((d) => d.current)
  return !!me && now - me.created_at >= REVOKE_DELAY_MS
}

/** Сначала это устройство, дальше — кто был в сети позже. */
export function sortDevices(devices: AccountDevice[]): AccountDevice[] {
  return [...devices].sort((a, b) => (a.current !== b.current ? (a.current ? -1 : 1) : b.last_seen_at - a.last_seen_at))
}

/** Логин по правилам сервера: 3–24 символа, латиница, цифры, «_» и «.». */
export function loginProblem(raw: string): string | null {
  const login = raw.trim().replace(/^@/, '').toLowerCase()
  if (login.length < 3 || login.length > 24) return 'Логин — от 3 до 24 символов'
  if (!/^[a-z0-9_.]+$/.test(login)) return 'Только латиница, цифры, «_» и «.»'
  return null
}

export const passwordProblem = (p: string): string | null => (p.length < 8 ? 'Пароль — от 8 символов' : null)

/** Нужен ли экран входа: сервер ответил, а сессии нет. Офлайн-режим — никогда. */
export function needsGate(s: { signedIn: boolean; reachable: boolean; offline: boolean }): boolean {
  return !s.offline && s.reachable && !s.signedIn
}

const call = <T>(cmd: string, args?: Record<string, unknown>) => invoke<T>(cmd, args)

class Account {
  user = $state<AccountUser | null>(null)
  signedIn = $state(false)
  sessionGeneration = $state(0)
  /** Сервер ответил на `/health` при последней проверке. */
  reachable = $state(false)
  pinging = $state(false)
  private probeId = 0
  private probeIssue = $state('')
  get connectionIssue(): string {
    if (offline.on) return t('Офлайн-режим')
    return t(this.probeIssue || SONAR_REQUEST_FAILED)
  }
  checked = $state(false)
  identityReady = $state(false)
  server = $state('')
  /** Аккаунт заблокирован (`403 account_banned`): ворота показывают срок и причину вместо обычного входа. */
  banned = $state<Ban | null>(null)
  /**
   * Первый синк после входа или регистрации (`account_sync`): закончился — значит, входы в сервисы с других устройств
   * уже приехали (`services-changed` уходит до ответа команды). Не падает: сбой синка тоже «закончился». `null` — после
   * входа синк не запускали (сессия поднята при старте приложения, дальше работает фоновый).
   */
  firstSync: Promise<void> | null = null

  readonly gate = $derived(needsGate({ signedIn: this.signedIn, reachable: this.reachable, offline: offline.on }))

  async init(onLocalStatus?: () => void) {
    if (!isTauri) { onLocalStatus?.(); return }
    const generation = this.sessionGeneration
    const st = await call<{ server: string; signed_in: boolean; user: AccountUser | null }>('account_status')
    if (generation === this.sessionGeneration) {
      if (this.user?.id !== st.user?.id || this.server !== st.server || this.signedIn !== st.signed_in) {
        const changed = !!this.server
        if (changed) this.sessionGeneration++
        this.invalidateSession(changed)
      }
      this.server = st.server
      this.signedIn = st.signed_in
      this.user = st.user
    }
    // Native account_status has already loaded local identity. /health is not a prerequisite for local profile access.
    this.identityReady = true
    onLocalStatus?.()
    await this.ping()
    // Фон Rust (синк, «сейчас играет») узнал, что сессии больше нет или аккаунт заблокирован: выходим сразу.
    void listen<string>('account-ended', (ev) => void this.confirmEnded(ev.payload))
    if (this.signedIn && this.reachable) {
      void this.refresh()
      void call('account_report_device').catch(() => {})
    }
  }

  /** Перепроверить сервер (кнопка «Повторить» на плашке, смена офлайн-режима). */
  async ping(diagnostic = false) {
    const id = ++this.probeId
    this.pinging = true
    let ok = false
    let issue = ''
    if (diagnostic) {
      issue = (await sonarProbe()) ?? ''
      ok = !issue
    } else {
      try { ok = await call<boolean>('account_ping') } catch (e) { issue = sonarFailureKey(e) }
    }
    if (id !== this.probeId) return
    this.pinging = false
    this.probeIssue = issue
    this.reachable = ok
    this.checked = true
    // Do not hold up local sign-in/startup while diagnosing an actual failed transport.
    if (!diagnostic && issue === SONAR_TRANSPORT && !offline.on) void this.ping(true)
  }

  /** Уведомление из фона могло простоять в очереди окна до следующего успешного входа. */
  private async confirmEnded(error: string) {
    const generation = this.sessionGeneration
    const status = await call<{ signed_in: boolean }>('account_status').catch(() => null)
    if (generation === this.sessionGeneration && status?.signed_in === false) this.ended(error)
  }

  /** Только ответ текущего входа вправе завершить его или показать результат операции. */
  private async request<T>(cmd: string, args?: Record<string, unknown>): Promise<T> {
    const generation = this.sessionGeneration
    try {
      const result = await call<T>(cmd, args)
      if (generation !== this.sessionGeneration) throw new Error(t('Сессия сменилась — повтори'))
      return result
    } catch (e) {
      if (generation === this.sessionGeneration && sessionEnded(e)) this.ended(e)
      throw e
    }
  }

  private ended(e: unknown) {
    const ban = parseBan(e)
    if (ban) this.banned = ban
    this.dropLocal()
  }

  private invalidateSession(changed: boolean) {
    accountScopeChanged(changed)
    // Сбрасываем черновики до записи имени. Новые поля переживут запоздалую загрузку настроек.
    if (changed) void settings.changeLibrary()
  }

  private dropLocal() {
    const changed = this.signedIn || !!this.user
    this.sessionGeneration++
    this.invalidateSession(changed)
    this.signedIn = false
    this.user = null
    freeTest.sync(null) // режим «Тестировать как бесплатный» — только для вошедшего Dev
    this.firstSync = null
    this.watchExpiry(null)
    clearShareCodes() // коды коротких ссылок — по аккаунту: выход, отзыв сессии и бан их стирают
    // каналы сборок — права этого аккаунта: после выхода «Только мне» не показываем (docs/UPDATE_CHANNELS.md)
    if (settings.get('update.known_channels').length) settings.set('update.known_channels', [])
    for (const cb of this.signedOutHooks) {
      try {
        cb()
      } catch (e) {
        console.warn('выход из аккаунта: обработчик упал', e)
      }
    }
  }

  private signedOutHooks: Array<() => void> = []
  /** Выход, отозванная сессия или бан: подписчики чистят своё локальное (без импорта их сюда — иначе цикл). */
  onSignedOut(cb: () => void): () => void {
    this.signedOutHooks.push(cb)
    return () => {
      this.signedOutHooks = this.signedOutHooks.filter((f) => f !== cb)
    }
  }

  private expiryTimer: ReturnType<typeof setTimeout> | null = null
  /** Срок Deep кончился, пока Sonar открыт, — перечитать подписку, чтобы замки и значок обновились сами. */
  private watchExpiry(user: AccountUser | null) {
    if (this.expiryTimer) clearTimeout(this.expiryTimer)
    this.expiryTimer = null
    const wait = expiryDelay(user?.subscription?.until, Date.now())
    if (wait !== null) this.expiryTimer = setTimeout(() => void this.refresh(), wait)
  }

  private apply(user: AccountUser, newSession = false) {
    const changed = !this.signedIn || this.user?.id !== user.id
    if (newSession || changed) {
      this.sessionGeneration++
      this.invalidateSession(changed)
    }
    this.banned = null
    this.user = user
    freeTest.sync(user) // другой аккаунт или `/me` без `dev` — тест Free выключается
    // только что вошли — сразу синк с сервером (лайки, плейлисты, настройки с других устройств); промис — до `signedIn`,
    // чтобы тот, кто среагирует на вход, уже мог его ждать
    if (changed) this.firstSync = call('account_sync').then(() => {}, () => {})
    this.signedIn = true
    this.watchExpiry(user)
    // Профиль на ПК — из аккаунта: имя и @username те же, что видят друзья и сайт.
    settings.set('profile.name', user.display_name)
    settings.set('profile.username', user.username)
    // каналы сборок из ответа сервера — на устройство: «Только мне» остаётся видно, пока сервер Sonar лежит
    const channels = channelsToRemember(user)
    if (channels && channels.join() !== settings.get('update.known_channels').join()) settings.set('update.known_channels', channels)
  }

  async refresh() {
    const generation = this.sessionGeneration
    try {
      const user = await call<AccountUser>('account_me')
      if (generation === this.sessionGeneration) this.apply(user)
    } catch (e) {
      if (generation === this.sessionGeneration && sessionEnded(e)) this.ended(e)
    }
  }

  /** Свежий `/me` для проверки беты (docs/UPDATE_CHANNELS.md): права читаются заново при каждой проверке. Сессии нет —
   *  `null` (и выход, как у `refresh`); сервер не ответил — ошибка, без тихого перехода на старые права. */
  async reread(): Promise<AccountUser | null> {
    const generation = this.sessionGeneration
    try {
      const user = await call<AccountUser>('account_me')
      if (generation !== this.sessionGeneration) return null
      this.apply(user)
      return user
    } catch (e) {
      if (generation !== this.sessionGeneration) return null
      if (!sessionEnded(e)) throw e
      this.ended(e)
      return null
    }
  }

  /** Вход или регистрация: заблокированному сервер отвечает `account_banned` — показываем срок и причину. */
  private async enter(run: () => Promise<AccountUser>) {
    const generation = this.sessionGeneration
    try {
      const user = await run()
      if (generation !== this.sessionGeneration) throw new Error(t('Сессия сменилась — повтори'))
      this.apply(user, true)
    } catch (e) {
      if (generation !== this.sessionGeneration) throw e
      const ban = parseBan(e)
      if (!ban) throw e
      this.banned = ban
      throw new Error(t('Учётная запись заблокирована'))
    }
  }

  async login(login: string, password: string) {
    await this.enter(() => call<AccountUser>('account_login', { login: login.trim().replace(/^@/, ''), password }))
    void call('account_report_device').catch(() => {})
  }

  async register(login: string, password: string) {
    await this.enter(() => call<AccountUser>('account_register', { login: login.trim().replace(/^@/, '').toLowerCase(), password }))
  }

  async logout() {
    const generation = this.sessionGeneration
    await call('account_logout').catch(() => {})
    if (generation === this.sessionGeneration) this.dropLocal()
  }

  async update(patch: { username?: string; display_name?: string }) {
    const generation = this.sessionGeneration
    const user = await this.request<AccountUser>('account_update', { username: patch.username ?? null, displayName: patch.display_name ?? null })
    if (generation === this.sessionGeneration) this.apply(user)
  }

  changePassword(oldPassword: string | null, newPassword: string) {
    return this.request<void>('account_password', { oldPassword, newPassword })
  }

  async devices() {
    return sortDevices(await this.request<AccountDevice[]>('account_devices'))
  }

  renameDevice(id: string, name: string) {
    return this.request<AccountDevice>('account_rename_device', { id, name })
  }

  revokeDevice(id: string) {
    return this.request<void>('account_revoke_device', { id })
  }

  apiKey() {
    return this.request<ApiKey>('account_api_key')
  }

  newApiKey() {
    return this.request<ApiKey>('account_api_key_new')
  }

  deleteApiKey() {
    return this.request<void>('account_api_key_delete')
  }

  /** Вебхуки (API.md «Вебхуки»): сырой ответ — разбирает `lib/webhooks.ts`. */
  webhooks() {
    return this.request<unknown>('account_webhooks')
  }

  /** Новый вебхук; в ответе один раз — `secret` для проверки подписи. */
  addWebhook(url: string, events: readonly string[]) {
    return this.request<Record<string, unknown>>('account_webhook_add', { url, events: [...events] })
  }

  deleteWebhook(id: string) {
    return this.request<void>('account_webhook_delete', { id })
  }

  testWebhook(id: string) {
    return this.request<{ ok: boolean; webhook: unknown }>('account_webhook_test', { id })
  }

  telegramStart(purpose: 'login' | 'link') {
    return call<TelegramStart>('account_tg_start', { purpose })
  }

  /** Опрос входа через Telegram или другое устройство; пришла сессия — уже вошли. */
  async poll(kind: 'telegram' | 'link', id: string): Promise<PollStatus> {
    const generation = this.sessionGeneration
    const out = kind === 'telegram'
      ? await call<{ status: PollStatus; user: AccountUser | null }>('account_tg_poll', { id })
      : await call<{ status: PollStatus; user: AccountUser | null }>('account_link_poll', { code: id })
    if (generation !== this.sessionGeneration) return 'rejected'
    if (out.status === 'approved' && out.user) {
      this.apply(out.user, true)
      void call('account_report_device').catch(() => {})
    }
    return out.status
  }

  unlinkTelegram() {
    return this.request<void>('account_tg_unlink')
  }

  quickLink() {
    return call<QuickLink>('account_link_create')
  }

  linkInfo(link: string) {
    return this.request<LinkInfo>('account_link_info', { link })
  }

  decideLink(code: string, approve: boolean) {
    return this.request<void>('account_link_decide', { code, approve })
  }

  /** Код короткой ссылки «Поделиться» (`POST /api/share`); без входа — сразу ошибка, фронт делает длинную. */
  async lookupListLink(source: string, scopeToken: string) {
    const result = await this.request<{ code: string | null }>('account_list_link', { source, scopeToken })
    return result.code
  }

  async revokeListLink(code: string, scopeToken: string) {
    return (await this.request<{ ok: boolean }>('account_list_link', { code, scopeToken })).ok
  }

  shareCode(body: Record<string, unknown>, scopeToken?: string) {
    if (!this.signedIn) return Promise.reject(new Error('signed_out'))
    // отозванная сессия или бан — request выводит из аккаунта; ссылка всё равно уходит длинной (quickShareLink)
    return this.request<{ code: string }>('account_share', { body, scopeToken }).then((r) => r.code)
  }

  /** Снимок плейлиста или альбома по коду ссылки `/p/<код>` — без входа тоже. */
  checkSharedList(code: string) {
    return call<void>('account_share_get', { code, head: true })
  }

  sharedList(code: string) {
    return call<unknown>('account_share_get', { code })
  }
}

export const account = new Account()
