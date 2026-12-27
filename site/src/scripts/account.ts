// Живая часть /account: вид (загрузка / вход / вкладки) по `GET /api/web/me`, вход по паролю и через Telegram,
// вкладки с хэшем адреса, «Профиль» и ключ API. Логика разбора — `lib/account.ts` (покрыта тестами); запросы — только
// к своему `/api/web/*` с cookie `sonar_web` (CSP `connect-src 'self'`).
import { failureKind, fetchSonar, SonarHttpError } from '../lib/sonar-response'
import {
  TELEGRAM_MAX_FAILS,
  TELEGRAM_POLL_MS,
  apiErrorKind,
  avatarLetter,
  dayLabel,
  maskKey,
  moveTab,
  parseTabHash,
  readApiKey,
  readProfile,
  readTelegramPoll,
  readTelegramStart,
  tabHash,
  TAB_IDS,
  type AccountProfile,
  type ApiKey,
  type TabId,
} from '../lib/account'
import { readProfileExtras, seatsLabel, subscriptionCard, telegramLabel, type ProfileExtras, type SubscriptionTemplates } from '../lib/account-profile'
import { afterMe, decideLinkEntry, readBotLogin, readLoginToken, readMeUsername, type MeKind } from '../lib/account-bot-login'
import { parseSupportHash, supportHash } from '../lib/account-support'
import { readWho } from '../lib/header-session'
import { readPayments } from '../lib/pay-live'
import { initDownload } from './account-download'
import { initPurchases } from './account-purchases'
import { initOwnerTopup } from './account-owner-topup'
import { initReferral } from './account-referral'
import { initSecurity } from './account-security'
import { initSubscription } from './account-subscription'
import { initSupport } from './account-support'
import { applyWho, clearWhoCookie } from './header-who'
import type { Lang } from '../i18n'

interface AccountStrings {
  bootFailure: Record<ReturnType<typeof failureKind>, string>
  lang: Lang
  loginErrors: Record<'needLogin' | 'needPassword' | 'bad_credentials' | 'too_many' | 'banned' | 'generic' | 'network', string>
  signingIn: string
  signIn: string
  telegram: Record<'failed' | 'denied' | 'expired' | 'lost', string>
  botLogin: Record<'signedIn' | 'expired' | 'close' | 'confirm' | 'confirmYes' | 'confirmStay', string>
  expired: string
  logoutFailed: string
  loggingOut: string
  logout: string
  keyDate: string
  show: string
  hide: string
  copy: string
  copied: string
  copyFailed: string
  keyFailed: string
  confirm: Record<'replace' | 'revoke', { text: string; yes: string }>
}

type ViewName = 'loading' | 'unreachable' | 'login' | 'confirm' | 'app'
type KeyAction = 'replace' | 'revoke'

interface ApiResult {
  readonly ok: boolean
  readonly status: number
  readonly data: unknown
}

const COPIED_MS = 1800

/** Запрос к `/api/web/*`. Нет связи — исключение; ответ сервера (в том числе ошибка) — всегда `ApiResult`. */
async function api(path: string, init: { method?: string; body?: unknown } = {}): Promise<ApiResult> {
  const hasBody = init.body !== undefined
  const res = await fetchSonar(`/api/web${path}`, {
    ...(path === '/me' ? { signal: AbortSignal.timeout(8_000) } : {}),
    method: init.method ?? 'GET',
    credentials: 'same-origin',
    cache: 'no-store',
    headers: { Accept: 'application/json', ...(hasBody ? { 'Content-Type': 'application/json' } : {}) },
    body: hasBody ? JSON.stringify(init.body) : undefined,
  })
  const data: unknown = res.status === 204 ? null : await res.json().catch(() => null)
  return { ok: res.ok, status: res.status, data }
}

const sleep = (ms: number) => new Promise<void>((done) => setTimeout(done, ms))

function show(el: HTMLElement | null, on: boolean): void {
  if (el) el.hidden = !on
}

function setError(el: HTMLElement | null, message: string): void {
  if (!el) return
  el.textContent = message
  el.hidden = !message
}

/** Ник можно переименовать и занять заново. Только ID из подтверждённого ответа сессии. */
function accountId(data: unknown): string | null {
  const user = data && typeof data === 'object' && 'user' in data ? data.user : null
  const id = user && typeof user === 'object' && 'id' in user ? user.id : null
  return typeof id === 'string' && id.trim() ? id : null
}

export function initAccount(root: HTMLElement): void {
  const raw = root.querySelector('[data-account-strings]')?.textContent
  if (!raw) return
  const s = JSON.parse(raw) as AccountStrings
  const pick = <T extends HTMLElement>(selector: string): T | null => root.querySelector<T>(selector)

  // ---- виды ----

  const views = new Map<ViewName, HTMLElement>()
  root.querySelectorAll<HTMLElement>('[data-view]').forEach((el) => views.set(el.dataset.view as ViewName, el))
  const setView = (name: ViewName) => views.forEach((el, key) => show(el, key === name))

  const signedNote = initSignedNote(root)

  let owner: string | null = null
  let epoch = 0
  let scrollTarget: { tab: TabId; top: number } | null = null
  // Только оперативная память этой страницы. Никаких данных формы в истории или хранилище.
  let resume: {
    owner: string
    tab: TabId
    top: number
    support: ReturnType<typeof support.snapshot>
    subscription: ReturnType<typeof subscription.snapshot>
  } | null = null

  const toLogin = (message = '', tone: 'error' | 'note' = 'error', reason: 'expired' | 'logout' | 'switch' = 'logout') => {
    epoch++
    const tab = parseTabHash(location.hash)
    resume = reason === 'expired' && owner ? {
      owner, tab, top: scrollTarget?.tab === tab ? scrollTarget.top : window.scrollY,
      support: support.snapshot(), subscription: subscription.snapshot(),
    } : null
    if (!views.get('app')?.hidden) {
      history.replaceState(history.state, '', location.pathname + location.search)
      tabs.select('profile', false)
    }
    owner = null
    scrollTarget = null
    signedNote.hide()
    const confirmation = pick('[data-confirm-text]')
    if (confirmation) confirmation.textContent = ''
    // шапка не должна и дальше показывать кружок человека, которого уже нет
    if (reason !== 'switch') clearWhoCookie()
    applyWho(null)
    profile.reset()
    ownerTopup.reset()
    referral.reset()
    subscription.reset()
    security.reset()
    purchases.reset()
    support.reset()
    download.reset()
    pick<HTMLFormElement>('[data-login]')?.reset()
    setView('login')
    window.scrollTo({ top: 0, behavior: 'instant' })
    setError(pick('[data-login-error]'), tone === 'error' ? message : '')
    setError(pick('[data-login-note]'), tone === 'note' ? message : '')
  }

  // ---- вкладки ----

  const tabs = initTabs(root)

  // ---- профиль ----

  const lost = () => {
    if (!views.get('app')?.hidden) toLogin(s.expired, 'note', 'expired')
  }
  const profile = initProfile(root, s, lost)
  const ownerTopup = initOwnerTopup(root, api)
  const referral = initReferral(root, lost)
  const subscription = initSubscription(root, lost)
  const security = initSecurity(root, {
    onSessionLost: lost,
    onSignedOut: (message) => toLogin(message, 'note'),
  })
  const purchases = initPurchases(root, lost)
  const support = initSupport(root, lost)
  const download = initDownload(root, lost)

  async function enterApp(data: unknown): Promise<void> {
    const current = ++epoch
    owner = accountId(data)
    const draft = owner && resume?.owner === owner ? resume : null
    resume = null
    applyWho(readWho(document.cookie))
    setView('app')
    if (draft) {
      scrollTarget = { tab: draft.tab, top: draft.top }
      const hash = draft.tab === 'support' ? supportHash(draft.support?.id ?? null) : tabHash(draft.tab)
      history.replaceState(history.state, '', location.pathname + location.search + hash)
      tabs.select(draft.tab, false)
    }
    const loading = {
      profile: profile.load(),
      subscription: subscription.load(draft?.subscription),
      security: security.load(),
      purchases: purchases.load(),
      support: support.load(draft?.support),
      download: download.load(),
    }
    void referral.load()
    void ownerTopup.load()
    if (draft) {
      await loading[draft.tab]
      if (current !== epoch) return
      scrollTarget = null
      if (parseTabHash(location.hash) === draft.tab) {
        window.scrollTo({ top: draft.top, behavior: 'instant' })
      }
    } else await loading.profile
  }

  // В соседней вкладке могли выйти или войти под другим аккаунтом.
  let checking = false
  async function recheck() {
    if (checking || document.hidden || views.get('app')?.hidden) return
    if (!owner) return support.refresh()
    checking = true
    const current = epoch
    try {
      const res = await api('/me')
      if (current !== epoch) return
      if (res.status === 401) return lost()
      if (res.status === 403) return toLogin(s.loginErrors.banned)
      if (res.ok && accountId(res.data) !== owner) {
        toLogin('', 'note', 'switch')
        if (accountId(res.data)) await enterApp(res.data)
      } else if (res.ok) support.refresh()
    } catch {
      // Ошибка связи сама по себе не завершает сессию.
    } finally {
      checking = false
    }
  }
  document.addEventListener('visibilitychange', recheck)
  window.addEventListener('pageshow', event => { if (event.persisted) void recheck() })

  // ---- вход ----

  initLogin(root, s, enterApp)

  // ---- выход ----

  // кнопок две: текстовая в шапке кабинета и значок в баннере профиля (на вкладке «Профиль» видна только вторая)
  const logoutBtns = [...root.querySelectorAll<HTMLButtonElement>('[data-logout]')]
  const logoutError = pick('[data-logout-error]')
  for (const btn of logoutBtns) {
    const labelled = !btn.hasAttribute('data-logout-icon')
    btn.addEventListener('click', async () => {
      logoutBtns.forEach((b) => (b.disabled = true))
      // Ответ об оплате может прийти раньше подтверждения выхода.
      ownerTopup.reset()
      if (labelled) btn.textContent = s.loggingOut
      setError(logoutError, '')
      try {
        const res = await api('/logout', { method: 'POST' })
        if (!res.ok) throw new Error(`logout: ${res.status}`)
        toLogin()
      } catch (err) {
        console.warn('account: выход не удался', err)
        setError(logoutError, s.logoutFailed)
        void ownerTopup.load()
      } finally {
        logoutBtns.forEach((b) => (b.disabled = false))
        if (labelled) btn.textContent = s.logout
      }
    })
  }

  // ---- старт ----

  /** Вход по коду из адреса: `done` — исход ясен (вошли, бан); `expired` — ссылка устарела, но cookie могла остаться — идём в `/me`; `fallback` — обычный путь через `/me`. */
  async function loginByCode(token: string): Promise<'done' | 'expired' | 'fallback'> {
    let res: ApiResult
    try {
      res = await api('/bot-login', { method: 'POST', body: { code: token } })
    } catch (err) {
      console.warn('account: вход по коду: нет связи', err)
      return 'fallback'
    }
    const result = readBotLogin(res.status, res.data)
    if (result.kind === 'fallback') return 'fallback'
    if (result.kind === 'expired') return 'expired'
    if (result.kind === 'banned') toLogin(s.loginErrors.banned)
    else {
      signedNote.show(s.botLogin.signedIn.replace('{username}', result.username), result.username !== '')
      await enterApp(res.data)
    }
    return 'done'
  }

  /** Ответ `/me` → что нужно решению `afterMe`; остальные ответы — ошибка сервера (исключение). */
  function readMeKind(res: ApiResult): MeKind {
    if (res.ok) {
      if (!res.data || typeof res.data !== 'object' || !('user' in res.data) || !res.data.user || typeof res.data.user !== 'object') {
        throw new Error('Invalid /me response')
      }
      return 'ok'
    }
    if (res.status >= 500) throw new SonarHttpError(res.status)
    const kind = apiErrorKind(res.status, res.data)
    if (kind === 'unauthorized' || kind === 'banned') return kind
    throw new SonarHttpError(res.status)
  }

  /** Ник того, кто уже вошёл в этом браузере; нет сессии или `/me` не ответил — `null` (дальше пойдём по коду, как без проверки). */
  async function currentUsername(): Promise<string | null> {
    try {
      const res = await api('/me')
      return res.ok ? readMeUsername(res.data) : null
    } catch (err) {
      console.warn('account: проверка текущего входа не удалась', err)
      return null
    }
  }

  /** Старт кабинета: по коду из ссылки (если он есть) и затем по `/me`. */
  async function startWith(token: string | null): Promise<void> {
    setView('loading')
    try {
      const byCode = token ? await loginByCode(token) : 'fallback'
      if (byCode === 'done') return
      const res = await api('/me')
      const next = afterMe(byCode === 'expired', readMeKind(res))
      if (next === 'app') return await enterApp(res.data)
      if (next === 'banned') return toLogin(s.loginErrors.banned)
      toLogin(next === 'login-expired' ? s.botLogin.expired : '', next === 'login-expired' ? 'note' : 'error')
    } catch (err) {
      console.warn('account: кабинет не загрузился', err)
      const message = pick('[data-boot-message]')
      if (message) message.textContent = s.bootFailure[failureKind(err)]
      setView('unreachable')
    }
  }

  // Код из ссылки, ждущий ответа человека: только в памяти.
  let pendingToken: string | null = null

  /** Уже вошёл, а в ссылке из бота — код: вход по нему закроет текущий, поэтому спрашиваем. */
  function askConfirm(token: string, username: string): void {
    pendingToken = token
    const text = pick('[data-confirm-text]')
    if (text) text.textContent = s.botLogin.confirm.replace('{username}', username)
    setView('confirm')
    pick<HTMLElement>('[data-confirm-yes]')?.focus()
  }

  const answerConfirm = (useCode: boolean) => {
    const token = pendingToken
    pendingToken = null
    void startWith(useCode ? token : null)
  }
  pick('[data-confirm-yes]')?.addEventListener('click', () => answerConfirm(true))
  pick('[data-confirm-stay]')?.addEventListener('click', () => answerConfirm(false))

  async function boot(): Promise<void> {
    setView('loading')
    // Код из адреса убираем до любого запроса: он не должен остаться в истории и уйти дальше в Referer.
    const { token, cleanUrl } = readLoginToken(location.href)
    if (cleanUrl !== location.href) history.replaceState(null, '', cleanUrl)
    const entry = decideLinkEntry(token, token ? await currentUsername() : null)
    if (entry.kind === 'confirm') return askConfirm(entry.token, entry.username)
    await startWith(entry.kind === 'login' ? entry.token : null)
  }

  pick('[data-boot-retry]')?.addEventListener('click', () => void boot())
  tabs.select(parseTabHash(location.hash), false)
  void boot()
}

// ---- заметка «Ты вошёл как @ник» ----

/** Заметка над вкладками после входа по ссылке из бота; закрывается крестиком, после перезагрузки её нет. */
function initSignedNote(root: HTMLElement): { show: (text: string, on: boolean) => void; hide: () => void } {
  const box = root.querySelector<HTMLElement>('[data-signed-note]')
  const label = root.querySelector<HTMLElement>('[data-signed-note-text]')
  const hide = () => {
    show(box, false)
    if (label) label.textContent = ''
  }
  root.querySelector('[data-signed-note-close]')?.addEventListener('click', hide)
  return {
    show: (text, on) => {
      if (label) label.textContent = text
      show(box, on)
    },
    hide,
  }
}

// ---- вкладки ----

function initTabs(root: HTMLElement): { select: (id: TabId, writeHash: boolean) => void } {
  const list = root.querySelector<HTMLElement>('[data-tablist]')
  const tabEls = new Map<TabId, HTMLElement>()
  const panels = new Map<TabId, HTMLElement>()
  for (const id of TAB_IDS) {
    const tab = root.querySelector<HTMLElement>(`[data-tab="${id}"]`)
    const panel = root.querySelector<HTMLElement>(`[data-panel="${id}"]`)
    if (tab) tabEls.set(id, tab)
    if (panel) panels.set(id, panel)
  }

  const reduceMotion = window.matchMedia('(prefers-reduced-motion: reduce)').matches

  const select = (id: TabId, writeHash: boolean) => {
    for (const [key, tab] of tabEls) {
      const on = key === id
      tab.setAttribute('aria-selected', String(on))
      tab.tabIndex = on ? 0 : -1
      show(panels.get(key) ?? null, on)
    }
    const active = tabEls.get(id)
    if (list && active) {
      const box = list.getBoundingClientRect()
      const at = active.getBoundingClientRect()
      const left = list.scrollLeft + (at.left - box.left) - (box.width - at.width) / 2
      list.scrollTo({ left, behavior: reduceMotion ? 'auto' : 'smooth' })
    }
    // замена, а не новая запись: «назад» уводит со страницы, а не листает вкладки;
    // открытое обращение (`#support/12`) повторный клик по своей вкладке не стирает
    const keepTicket = id === 'support' && parseSupportHash(location.hash) !== null
    if (writeHash && !keepTicket && location.hash !== tabHash(id)) history.replaceState(history.state, '', `${location.pathname}${location.search}${tabHash(id)}`)
  }

  for (const [id, tab] of tabEls) {
    tab.addEventListener('click', () => select(id, true))
    tab.addEventListener('keydown', (e) => {
      const next = moveTab(id, e.key)
      if (!next) return
      e.preventDefault()
      select(next, true)
      tabEls.get(next)?.focus()
    })
  }
  window.addEventListener('hashchange', () => select(parseTabHash(location.hash), false))
  return { select }
}

// ---- вход: пароль и Telegram ----

function initLogin(root: HTMLElement, s: AccountStrings, onSignedIn: (data: unknown) => Promise<void>): void {
  const form = root.querySelector<HTMLFormElement>('[data-login]')
  const submit = root.querySelector<HTMLButtonElement>('[data-login-submit]')
  const submitText = root.querySelector<HTMLElement>('[data-login-submit-text]')
  const error = root.querySelector<HTMLElement>('[data-login-error]')
  const note = root.querySelector<HTMLElement>('[data-login-note]')
  const tgStart = root.querySelector<HTMLButtonElement>('[data-telegram-start]')
  const tgWait = root.querySelector<HTMLElement>('[data-telegram-wait]')
  const tgLink = root.querySelector<HTMLAnchorElement>('[data-telegram-link]')
  const tgError = root.querySelector<HTMLElement>('[data-telegram-error]')
  if (!form) return

  const errorText = (status: number, data: unknown): string => {
    const kind = apiErrorKind(status, data)
    if (kind === 'unauthorized') return s.loginErrors.bad_credentials
    return s.loginErrors[kind]
  }

  // Нейтральная заметка («Аккаунт удалён») живёт до первого ввода или попытки входа.
  const hideNote = () => setError(note, '')
  form.addEventListener('input', hideNote)

  form.addEventListener('submit', async (e) => {
    e.preventDefault()
    hideNote()
    const loginInput = form.elements.namedItem('login') as HTMLInputElement
    const passwordInput = form.elements.namedItem('password') as HTMLInputElement
    const login = loginInput.value.trim()
    const password = passwordInput.value
    if (!login || !password) {
      setError(error, login ? s.loginErrors.needPassword : s.loginErrors.needLogin)
      ;(login ? passwordInput : loginInput).focus()
      return
    }
    setError(error, '')
    if (submit) submit.disabled = true
    if (submitText) submitText.textContent = s.signingIn
    try {
      const res = await api('/login', { method: 'POST', body: { login, password } })
      if (res.ok) {
        stopTelegram()
        form.reset()
        await onSignedIn(res.data)
        return
      }
      setError(error, errorText(res.status, res.data))
    } catch (err) {
      console.warn('account: вход не удался', err)
      setError(error, s.loginErrors.network)
    } finally {
      if (submit) submit.disabled = false
      if (submitText) submitText.textContent = s.signIn
    }
  })

  // Каждый запуск Telegram-входа — свой номер: отмена или новый запуск гасит старый опрос.
  let run = 0

  const stopTelegram = (message = '') => {
    run++
    tgLink?.removeAttribute('href')
    show(tgWait, false)
    show(tgStart, true)
    if (tgStart) tgStart.disabled = false
    setError(tgError, message)
  }

  async function pollTelegram(me: number, requestId: string, expiresAt: number): Promise<void> {
    let fails = 0
    while (run === me) {
      await sleep(TELEGRAM_POLL_MS)
      if (run !== me) return
      if (Date.now() > expiresAt) return stopTelegram(s.telegram.expired)
      try {
        const res = await api(`/telegram/poll/${encodeURIComponent(requestId)}`, { method: 'POST' })
        if (run !== me) return
        if (res.status === 404) return stopTelegram(s.telegram.expired)
        if (res.ok) {
          fails = 0
          const status = readTelegramPoll(res.data)
          if (status === 'approved') {
            stopTelegram()
            return await onSignedIn(res.data)
          }
          if (status === 'denied') return stopTelegram(s.telegram.denied)
          if (status === 'expired') return stopTelegram(s.telegram.expired)
        } else if (res.status !== 429) {
          fails++
        }
      } catch (err) {
        console.warn('account: опрос Telegram не ответил', err)
        fails++
      }
      if (fails >= TELEGRAM_MAX_FAILS) return stopTelegram(s.telegram.lost)
    }
  }

  tgStart?.addEventListener('click', async () => {
    const me = ++run
    hideNote()
    setError(tgError, '')
    tgStart.disabled = true
    try {
      const res = await api('/telegram/start', { method: 'POST' })
      const start = res.ok ? readTelegramStart(res.data, Date.now()) : null
      if (run !== me) return
      if (!start) {
        const kind = apiErrorKind(res.status, res.data)
        return stopTelegram(kind === 'too_many' ? s.loginErrors.too_many : s.telegram.failed)
      }
      if (tgLink) tgLink.href = start.link
      show(tgStart, false)
      show(tgWait, true)
      // после await браузер может не пустить вкладку без нажатия — тогда есть кнопка «Открыть бота»
      window.open(start.link, '_blank', 'noopener')
      await pollTelegram(me, start.requestId, start.expiresAt)
    } catch (err) {
      console.warn('account: вход через Telegram не начался', err)
      if (run === me) stopTelegram(s.loginErrors.network)
    }
  })

  root.querySelector('[data-telegram-cancel]')?.addEventListener('click', () => stopTelegram())
}

// ---- «Профиль» и ключ API ----

interface ProfileStrings {
  sub: SubscriptionTemplates
  actions: Record<'renew' | 'connect', string>
  seats: string
  telegram: Record<'linked' | 'none', string>
}

interface ProfileView {
  load: () => Promise<void>
  reset: () => void
}

function initProfile(root: HTMLElement, s: AccountStrings, onSessionLost: () => void): ProfileView {
  const q = <T extends HTMLElement>(selector: string): T | null => root.querySelector<T>(selector)
  const loading = q('[data-profile-loading]')
  const failed = q('[data-profile-failed]')
  const body = q('[data-profile-body]')
  const ps = JSON.parse(q('[data-profile-strings]')?.textContent ?? 'null') as ProfileStrings | null
  const keyNone = q('[data-key-none]')
  const keyHas = q('[data-key-has]')
  const keyValue = q('[data-key-value]')
  const keyDate = q('[data-key-date]')
  const keyActions = q('[data-key-actions]')
  const keyConfirm = q('[data-key-confirm]')
  const keyConfirmText = q('[data-key-confirm-text]')
  const keyConfirmYes = q<HTMLButtonElement>('[data-key-confirm-yes]')
  const keyError = q('[data-key-error]')
  const toggleBtn = q<HTMLButtonElement>('[data-key-toggle]')
  const copyBtn = q<HTMLButtonElement>('[data-key-copy]')
  const replaceBtn = q<HTMLButtonElement>('[data-key-replace]')
  const revokeBtn = q<HTMLButtonElement>('[data-key-revoke]')
  const createBtn = q<HTMLButtonElement>('[data-key-create]')

  let key: ApiKey | null = null
  let revealed = false
  let pending: KeyAction | null = null
  let copiedTimer = 0
  /** Номер загрузки: ответ устаревшего запроса (выход, повторная загрузка) ничего не рисует. */
  let run = 0

  const showState = (state: 'loading' | 'failed' | 'body') => {
    show(loading, state === 'loading')
    show(failed, state === 'failed')
    show(body, state === 'body')
  }

  // ---- шапка ----

  function renderWho(p: AccountProfile): void {
    const text = (selector: string, value: string) => {
      const el = q(selector)
      if (el) el.textContent = value
    }
    text('[data-name]', p.user.displayName)
    text('[data-head-nick]', `@${p.user.username}`)
    text('[data-avatar-letter]', avatarLetter(p.user))
    text('[data-stat-nick]', `@${p.user.username}`)
    text('[data-stat-since]', p.user.createdAt ? dayLabel(p.user.createdAt, s.lang) : '')
    show(q('[data-stat-since-box]'), p.user.createdAt !== null)

    const avatar = q<HTMLImageElement>('[data-avatar-img]')
    loadImage(avatar, p.user.avatarUrl, avatar)
    loadImage(q<HTMLImageElement>('[data-banner-img]'), p.bannerUrl, q('[data-banner]'))
  }

  /** Ряд цифр (Telegram, места) и карточка подписки: данные, которых нет в `readProfile`. */
  function renderExtras(extra: ProfileExtras, paymentsEnabled: boolean): void {
    if (!ps) return
    const text = (selector: string, value: string) => {
      const el = q(selector)
      if (el) el.textContent = value
    }
    text('[data-stat-telegram]', telegramLabel(extra.telegram, ps.telegram.linked, ps.telegram.none))
    text('[data-stat-seats]', extra.seats ? seatsLabel(extra.seats, ps.seats) : '')
    show(q('[data-stat-seats-box]'), extra.seats !== null)

    const card = subscriptionCard(extra.deep, Date.now(), s.lang, paymentsEnabled, ps.sub)
    text('[data-plan-line]', card.line)
    const action = q('[data-plan-action]')
    if (action && card.action) action.textContent = ps.actions[card.action]
    show(action, card.action !== null)
  }

  /** Картинка показывается, только когда загрузилась; нет адреса или ошибка — остаётся буква (у баннера — ничего). */
  function loadImage(img: HTMLImageElement | null, url: string | null, holder: HTMLElement | null): void {
    if (!img || !holder) return
    holder.hidden = true
    img.onload = () => (holder.hidden = false)
    img.onerror = () => (holder.hidden = true)
    if (url) img.src = url
    else img.removeAttribute('src')
  }

  // ---- ключ ----

  function renderKey(): void {
    setError(keyError, '')
    show(keyNone, key === null)
    show(keyHas, key !== null)
    if (!key) return
    if (keyValue) {
      keyValue.textContent = revealed ? key.key : maskKey(key.key)
      keyValue.dataset.revealed = String(revealed)
    }
    if (toggleBtn) toggleBtn.textContent = revealed ? s.hide : s.show
    if (keyDate) keyDate.textContent = key.createdAt ? s.keyDate.replace('{date}', dayLabel(key.createdAt, s.lang)) : ''
    show(keyDate, key.createdAt !== null)
    closeConfirm()
  }

  function openConfirm(action: KeyAction): void {
    pending = action
    if (keyConfirmText) keyConfirmText.textContent = s.confirm[action].text
    if (keyConfirmYes) keyConfirmYes.textContent = s.confirm[action].yes
    show(keyActions, false)
    show(keyConfirm, true)
    q<HTMLButtonElement>('[data-key-confirm-no]')?.focus()
  }

  function closeConfirm(): void {
    const was = pending
    pending = null
    show(keyConfirm, false)
    show(keyActions, true)
    if (was) (was === 'replace' ? replaceBtn : revokeBtn)?.focus()
  }

  /** Запрос к ключу: на время запроса кнопки заперты; 401 — вход, другая ошибка — строка под блоком. */
  async function changeKey(request: () => Promise<ApiResult>, apply: (res: ApiResult) => boolean): Promise<void> {
    const me = run
    const buttons = [toggleBtn, copyBtn, replaceBtn, revokeBtn, createBtn, keyConfirmYes]
    buttons.forEach((b) => b && (b.disabled = true))
    setError(keyError, '')
    try {
      const res = await request()
      if (me !== run) return
      if (apiErrorKind(res.status, res.data) === 'unauthorized' && !res.ok) return onSessionLost()
      if (res.ok && apply(res)) {
        pending = null
        renderKey()
        return
      }
      setError(keyError, s.keyFailed)
    } catch (err) {
      if (me !== run) return
      console.warn('account: ключ API не изменён', err)
      setError(keyError, s.keyFailed)
    } finally {
      if (me === run) buttons.forEach((b) => b && (b.disabled = false))
    }
  }

  const saveNewKey = (res: ApiResult): boolean => {
    const next = readApiKey(res.data)
    if (!next) return false
    key = next
    revealed = false
    return true
  }
  const newKey = () => changeKey(() => api('/api-key', { method: 'POST' }), saveNewKey)

  createBtn?.addEventListener('click', () => void newKey())
  toggleBtn?.addEventListener('click', () => {
    revealed = !revealed
    renderKey()
  })
  copyBtn?.addEventListener('click', async () => {
    if (!key) return
    try {
      await navigator.clipboard.writeText(key.key)
    } catch (err) {
      console.warn('account: буфер обмена недоступен', err)
      setError(keyError, s.copyFailed)
      return
    }
    setError(keyError, '')
    copyBtn.textContent = s.copied
    window.clearTimeout(copiedTimer)
    copiedTimer = window.setTimeout(() => (copyBtn.textContent = s.copy), COPIED_MS)
  })
  replaceBtn?.addEventListener('click', () => openConfirm('replace'))
  revokeBtn?.addEventListener('click', () => openConfirm('revoke'))
  q('[data-key-confirm-no]')?.addEventListener('click', closeConfirm)
  keyConfirmYes?.addEventListener('click', () => {
    if (pending === 'replace') void newKey()
    else if (pending === 'revoke')
      void changeKey(
        () => api('/api-key', { method: 'DELETE' }),
        () => {
          key = null
          revealed = false
          return true
        },
      )
  })

  // ---- загрузка ----

  /** Включена ли оплата — как во вкладке «Подписка»: `GET /api/config`; нет ответа — кнопки покупки не показываем. */
  async function paymentsEnabled(): Promise<boolean> {
    try {
      const res = await fetch('/api/config', { cache: 'no-store', credentials: 'same-origin', headers: { Accept: 'application/json' } })
      return res.ok ? readPayments(await res.json().catch(() => null)).enabled : false
    } catch (err) {
      console.warn('account: /api/config недоступен — кнопок оплаты в профиле нет', err)
      return false
    }
  }

  async function load(): Promise<void> {
    const me = ++run
    showState('loading')
    try {
      const [res, payments] = await Promise.all([api('/profile'), paymentsEnabled()])
      if (me !== run) return
      if (!res.ok && apiErrorKind(res.status, res.data) === 'unauthorized') return onSessionLost()
      const data = res.ok ? readProfile(res.data) : null
      if (!data) throw new Error(`profile: ${res.status}`)
      key = data.apiKey
      revealed = false
      renderWho(data)
      renderExtras(readProfileExtras(res.data), payments)
      renderKey()
      showState('body')
    } catch (err) {
      if (me !== run) return
      console.warn('account: профиль не загрузился', err)
      showState('failed')
    }
  }

  q('[data-profile-retry]')?.addEventListener('click', () => void load())

  function reset(): void {
    run++
    key = null
    revealed = false
    pending = null
    for (const b of [toggleBtn, copyBtn, replaceBtn, revokeBtn, createBtn, keyConfirmYes]) if (b) b.disabled = false
    for (const node of root.querySelectorAll('[data-name],[data-head-nick],[data-avatar-letter],[data-stat-nick],[data-stat-telegram],[data-stat-seats],[data-stat-since],[data-plan-line],[data-key-value],[data-key-date]')) {
      node.textContent = ''
    }
    loadImage(q('[data-avatar-img]'), null, q('[data-avatar-img]'))
    loadImage(q('[data-banner-img]'), null, q('[data-banner]'))
    if (keyValue) delete keyValue.dataset.revealed
    closeConfirm()
    renderKey()
    showState('loading')
  }

  return { load, reset }
}
