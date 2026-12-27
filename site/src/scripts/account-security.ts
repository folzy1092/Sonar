// Живая часть вкладки «Безопасность» кабинета (docs/WEB_ACCOUNT.md Э4): пароль, привязка Telegram, приватность,
// устройства, удаление аккаунта. Запросы — только к своему `/api/web/*` с cookie `sonar_web` (CSP `connect-src 'self'`).
// Логика разбора — `lib/account-security.ts` (покрыта тестами). Данные человека в разметку — только через textContent.
import { TELEGRAM_MAX_FAILS, TELEGRAM_POLL_MS, readTelegramPoll } from '../lib/account'
import {
  deleteDeepNote,
  lastSeenLabel,
  nickMatches,
  passwordProblem,
  privacyChoice,
  readDevices,
  readLinkStart,
  readLinkedAccount,
  readMeAccount,
  readPrivacy,
  securityErrorKey,
  type SecurityAccount,
  type SecurityContext,
  type SecurityDevice,
  type SecurityErrorKey,
  type SeenTemplates,
} from '../lib/account-security'
import type { Lang } from '../i18n'

interface SecStrings {
  lang: Lang
  errors: Record<SecurityErrorKey | 'network', string>
  pw: Record<'set' | 'none' | 'change' | 'create' | 'save' | 'saving' | 'needOld' | 'changed' | 'created' | 'eyeShow' | 'eyeHide', string>
  tg: Record<'linked' | 'none' | 'unlink' | 'unlinking' | 'failed' | 'denied' | 'expired' | 'lost', string>
  privacy: { failed: string }
  devices: { thisOne: string; seen: string; when: SeenTemplates; signOut: string; signingOut: string; signOutOthers: string }
  danger: { deleting: string; needPassword: string; deleted: string; nickLabel: string; deepNote: string }
}

export interface SecurityView {
  load: () => Promise<void>
  reset: () => void
}

/** Что делать, когда вкладка потеряла сессию: вернуть на вход, при желании — с сообщением. */
export interface SecurityHooks {
  onSessionLost: () => void
  onSignedOut: (message?: string) => void
}

interface Reply {
  readonly ok: boolean
  readonly status: number
  readonly data: unknown
}

/** Запрос к `/api/web/*`. Нет связи — исключение; ответ сервера (в том числе ошибка) — всегда `Reply`. */
async function call(path: string, init: { method?: string; body?: unknown } = {}): Promise<Reply> {
  const hasBody = init.body !== undefined
  const res = await fetch(`/api/web${path}`, {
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

function setText(el: HTMLElement | null, message: string): void {
  if (!el) return
  el.textContent = message
  el.hidden = !message
}

export function initSecurity(root: HTMLElement, hooks: SecurityHooks): SecurityView {
  const raw = root.querySelector('[data-sec-strings]')?.textContent
  if (!raw) return { load: async () => {}, reset: () => {} }
  const s = JSON.parse(raw) as SecStrings
  const q = <T extends HTMLElement>(selector: string): T | null => root.querySelector<T>(selector)

  let account: SecurityAccount | null = null
  /** Номер загрузки: ответ устаревшего запроса (выход, повторная загрузка) ничего не рисует. */
  let run = 0

  const loading = q('[data-sec-loading]')
  const failed = q('[data-sec-failed]')
  const body = q('[data-sec-body]')
  const showState = (state: 'loading' | 'failed' | 'body') => {
    show(loading, state === 'loading')
    show(failed, state === 'failed')
    show(body, state === 'body')
  }

  /** Ошибка ответа в текст; 401 — выход на вход (возвращает `true`, тогда текст показывать не нужно). */
  function failure(res: Reply, context: SecurityContext): { lost: boolean; text: string } {
    const key = securityErrorKey(res.status, res.data, context)
    if (key === 'unauthorized') {
      hooks.onSessionLost()
      return { lost: true, text: '' }
    }
    return { lost: false, text: s.errors[key] }
  }

  // ---- пароль ----

  /** Сколько в строке «Пароль» висит «Пароль задан» и (дольше — там длинная фраза про выход с других устройств) «Пароль сменён». */
  const FLASH_MS = 4000
  const FLASH_CHANGED_MS = 8000

  const pwForm = q<HTMLFormElement>('[data-pw-form]')
  const pwStatus = q('[data-pw-status]')
  const pwOpen = q<HTMLButtonElement>('[data-pw-open]')
  const pwOldRow = q('[data-pw-old-row]')
  const pwSubmit = q<HTMLButtonElement>('[data-pw-submit]')
  const pwEye = q<HTMLButtonElement>('[data-pw-eye]')
  const pwErrOld = q('[data-err-old]')
  const pwErrNext = q('[data-err-next]')
  const pwError = q('[data-pw-error]')
  const pwHintNext = q('[data-pw-next-hint]')
  const field = (form: HTMLFormElement | null, name: string) => form?.elements.namedItem(name) as HTMLInputElement | null
  let flashTimer = 0

  /** Ошибка под полем: текст, красная рамка и `aria-invalid`; пустой текст — убрать. */
  function setFieldError(input: HTMLInputElement | null, box: HTMLElement | null, message: string): void {
    setText(box, message)
    // подсказка «Не короче 8 символов» и ошибка под одним полем вместе не нужны
    if (input === field(pwForm, 'next') && pwHintNext) pwHintNext.hidden = message !== ''
    if (!input) return
    if (message) input.setAttribute('aria-invalid', 'true')
    else input.removeAttribute('aria-invalid')
  }

  function clearPasswordErrors(): void {
    setFieldError(field(pwForm, 'old'), pwErrOld, '')
    setFieldError(field(pwForm, 'next'), pwErrNext, '')
    setText(pwError, '')
  }

  function setEye(visible: boolean): void {
    const next = field(pwForm, 'next')
    if (next) next.type = visible ? 'text' : 'password'
    if (!pwEye) return
    pwEye.setAttribute('aria-pressed', String(visible))
    pwEye.setAttribute('aria-label', visible ? s.pw.eyeHide : s.pw.eyeShow)
  }

  /** Строка «Пароль»: состояние, подпись кнопки и ник для менеджера паролей. Пока висит «Пароль сменён», состояние не трогаем. */
  function renderPassword(): void {
    const has = account?.hasPassword === true
    if (pwStatus && !flashTimer) pwStatus.textContent = has ? s.pw.set : s.pw.none
    if (pwOpen) pwOpen.textContent = has ? s.pw.change : s.pw.create
    show(pwOldRow, has)
    const user = field(pwForm, 'username')
    if (user) {
      user.defaultValue = account?.username ?? ''
      user.value = account?.username ?? ''
    }
    setEye(false)
  }

  function flashPassword(message: string, ms = FLASH_MS): void {
    if (!pwStatus) return
    window.clearTimeout(flashTimer)
    pwStatus.textContent = message
    pwStatus.dataset.flash = ''
    flashTimer = window.setTimeout(() => {
      flashTimer = 0
      delete pwStatus.dataset.flash
      renderPassword()
    }, ms)
  }

  function clearFlash(): void {
    window.clearTimeout(flashTimer)
    flashTimer = 0
    if (pwStatus) delete pwStatus.dataset.flash
  }

  function openPassword(): void {
    clearPasswordErrors()
    show(pwForm, true)
    pwOpen?.setAttribute('aria-expanded', 'true')
    ;(account?.hasPassword ? field(pwForm, 'old') : field(pwForm, 'next'))?.focus()
  }

  /** Закрыть форму и стереть всё введённое: пароли нигде не хранятся, даже в черновике. */
  function closePassword(returnFocus: boolean): void {
    pwForm?.reset()
    clearPasswordErrors()
    setEye(false)
    show(pwForm, false)
    pwOpen?.setAttribute('aria-expanded', 'false')
    if (returnFocus) pwOpen?.focus()
    renderPassword()
  }

  pwOpen?.addEventListener('click', () => (pwForm?.hidden === false ? closePassword(true) : openPassword()))
  q('[data-pw-cancel]')?.addEventListener('click', () => closePassword(true))
  // мышь на «Отмене» не отнимает фокус у поля: иначе проверка по blur сдвинет разметку, и клик промахнётся
  q('[data-pw-cancel]')?.addEventListener('mousedown', (e) => e.preventDefault())
  pwEye?.addEventListener('click', () => setEye(pwEye.getAttribute('aria-pressed') !== 'true'))
  pwForm?.addEventListener('keydown', (e) => {
    if (e.key !== 'Escape') return
    e.preventDefault()
    e.stopPropagation()
    closePassword(true)
  })

  // проверка по blur: длину нового пароля; правка поля гасит его ошибку
  const oldInput = field(pwForm, 'old')
  const nextInput = field(pwForm, 'next')
  nextInput?.addEventListener('blur', () => {
    if (nextInput.value && passwordProblem(nextInput.value)) setFieldError(nextInput, pwErrNext, s.errors.password_short)
  })
  nextInput?.addEventListener('input', () => {
    setFieldError(nextInput, pwErrNext, '')
    setText(pwError, '')
  })
  oldInput?.addEventListener('input', () => {
    setFieldError(oldInput, pwErrOld, '')
    setText(pwError, '')
  })

  pwForm?.addEventListener('submit', async (e) => {
    e.preventDefault()
    if (!account || !pwSubmit || !oldInput || !nextInput) return
    clearPasswordErrors()
    const hadPassword = account.hasPassword
    if (hadPassword && !oldInput.value) {
      setFieldError(oldInput, pwErrOld, s.pw.needOld)
      return oldInput.focus()
    }
    if (passwordProblem(nextInput.value)) {
      setFieldError(nextInput, pwErrNext, s.errors.password_short)
      return nextInput.focus()
    }
    pwSubmit.disabled = true
    pwSubmit.textContent = s.pw.saving
    const current = run
    try {
      const payload = hadPassword ? { new_password: nextInput.value, old_password: oldInput.value } : { new_password: nextInput.value }
      const res = await call('/password', { method: 'PUT', body: payload })
      if (current !== run) return
      if (res.ok) {
        account = { ...account, hasPassword: true }
        closePassword(true)
        renderTelegram()
        renderDelete()
        flashPassword(hadPassword ? s.pw.changed : s.pw.created, hadPassword ? FLASH_CHANGED_MS : FLASH_MS)
        // смена пароля закрывает остальные сессии на сервере: список устройств перечитываем
        if (hadPassword) await reloadDevices().catch((err) => console.warn('account: устройства не перечитались после смены пароля', err))
        return
      }
      const err = failure(res, 'password')
      if (err.lost) return
      // ошибка стоит под полем, к которому относится; остальное — над кнопками
      const key = securityErrorKey(res.status, res.data, 'password')
      if (key === 'bad_old_password' || key === 'bad_password') {
        setFieldError(oldInput, pwErrOld, err.text)
        oldInput.focus()
      } else if (key === 'password_short') {
        setFieldError(nextInput, pwErrNext, err.text)
        nextInput.focus()
      } else {
        setText(pwError, err.text)
      }
    } catch (err) {
      if (current !== run) return
      console.warn('account: пароль не сохранён', err)
      setText(pwError, s.errors.network)
    } finally {
      pwSubmit.disabled = false
      pwSubmit.textContent = s.pw.save
    }
  })

  // ---- Telegram ----

  const tgStatus = q('[data-tg-status]')
  const tgWhy = q('[data-tg-why]')
  const tgLinkBtn = q<HTMLButtonElement>('[data-tg-link]')
  const tgUnlinkBtn = q<HTMLButtonElement>('[data-tg-unlink]')
  const tgWait = q('[data-tg-wait]')
  const tgUrl = q('[data-tg-url]')
  const tgOpen = q<HTMLAnchorElement>('[data-tg-open]')
  const tgError = q('[data-tg-error]')
  /** Каждый запуск привязки — свой номер: отмена, сброс или новый запуск гасит старый опрос. */
  let tgRun = 0

  function renderTelegram(): void {
    const linked = account?.telegramLinked === true
    if (tgStatus) tgStatus.textContent = !linked ? s.tg.none : account?.telegramName ? `@${account.telegramName}` : s.tg.linked
    show(tgLinkBtn, !linked)
    show(tgUnlinkBtn, linked)
    if (tgUnlinkBtn) {
      // Telegram — последний способ входа, пока нет пароля: сервер такое не даст, поэтому не даём и кнопку
      const locked = linked && account?.hasPassword !== true
      tgUnlinkBtn.textContent = s.tg.unlink
      tgUnlinkBtn.disabled = locked
    }
    setText(tgWhy, linked && account?.hasPassword !== true ? s.errors.no_password : '')
  }

  function stopTelegram(message = ''): void {
    tgRun++
    show(tgWait, false)
    if (tgLinkBtn) tgLinkBtn.disabled = false
    renderTelegram()
    setText(tgError, message)
  }

  async function pollLink(me: number, requestId: string, expiresAt: number): Promise<void> {
    let fails = 0
    while (tgRun === me) {
      await sleep(TELEGRAM_POLL_MS)
      if (tgRun !== me) return
      if (Date.now() > expiresAt) return stopTelegram(s.tg.expired)
      try {
        const res = await call(`/telegram/link/poll/${encodeURIComponent(requestId)}`)
        if (tgRun !== me) return
        if (res.status === 404) return stopTelegram(s.tg.expired)
        if (res.ok) {
          fails = 0
          const status = readTelegramPoll(res.data)
          if (status === 'approved') return await finishLink(me, res.data)
          if (status === 'denied') return stopTelegram(s.tg.denied)
          if (status === 'expired') return stopTelegram(s.tg.expired)
        } else if (securityErrorKey(res.status, res.data) === 'unauthorized') {
          tgRun++
          return hooks.onSessionLost()
        } else if (res.status !== 429) {
          fails++
        }
      } catch (err) {
        console.warn('account: опрос привязки Telegram не ответил', err)
        fails++
      }
      if (fails >= TELEGRAM_MAX_FAILS) return stopTelegram(s.tg.lost)
    }
  }

  /** Бот привязал Telegram: берём аккаунт из ответа, а если в нём его нет — перечитываем `/me`. */
  async function finishLink(me: number, data: unknown): Promise<void> {
    let next = readLinkedAccount(data)
    if (!next?.telegramLinked) {
      const res = await call('/me').catch(() => null)
      next = res?.ok ? readMeAccount(res.data) : null
    }
    if (tgRun !== me) return
    if (next) account = next
    stopTelegram()
  }

  tgLinkBtn?.addEventListener('click', async () => {
    const me = ++tgRun
    setText(tgError, '')
    tgLinkBtn.disabled = true
    try {
      const res = await call('/telegram/link/start', { method: 'POST' })
      if (tgRun !== me) return
      const start = res.ok ? readLinkStart(res.data, Date.now()) : null
      if (!start) {
        const err = failure(res, 'other')
        if (err.lost) return
        return stopTelegram(err.text === s.errors.generic ? s.tg.failed : err.text)
      }
      if (tgOpen) tgOpen.href = start.link
      if (tgUrl) tgUrl.textContent = start.link
      show(tgLinkBtn, false)
      show(tgWait, true)
      // после await браузер может не пустить вкладку без нажатия — тогда есть кнопка «Открыть бота»
      window.open(start.link, '_blank', 'noopener')
      await pollLink(me, start.requestId, start.expiresAt)
    } catch (err) {
      console.warn('account: привязка Telegram не началась', err)
      if (tgRun === me) stopTelegram(s.errors.network)
    }
  })
  q('[data-tg-cancel]')?.addEventListener('click', () => stopTelegram())

  tgUnlinkBtn?.addEventListener('click', async () => {
    setText(tgError, '')
    tgUnlinkBtn.disabled = true
    tgUnlinkBtn.textContent = s.tg.unlinking
    const current = run
    try {
      const res = await call('/telegram', { method: 'DELETE' })
      if (current !== run) return
      if (res.ok) {
        if (account) account = { ...account, telegramLinked: false, telegramName: '' }
        return renderTelegram()
      }
      const err = failure(res, 'unlink')
      if (!err.lost) setText(tgError, err.text)
    } catch (err) {
      if (current !== run) return
      console.warn('account: Telegram не отвязан', err)
      setText(tgError, s.errors.network)
    } finally {
      renderTelegram()
    }
  })

  // ---- приватность ----

  const selects = [...root.querySelectorAll<HTMLSelectElement>('select[data-privacy]')]
  const privacyError = q('[data-privacy-error]')
  /** Значения, как их знает сервер: к ним откатываем, если запись не прошла. */
  let saved: Readonly<Record<string, string>> = {}

  function renderPrivacy(): void {
    for (const select of selects) {
      const value = saved[select.dataset.privacy ?? '']
      if (value !== undefined) select.value = value
    }
  }

  for (const select of selects) {
    select.addEventListener('change', async () => {
      const key = select.dataset.privacy ?? ''
      const value = privacyChoice(key, select.value)
      const before = saved[key]
      setText(privacyError, '')
      if (value === null || before === undefined) return renderPrivacy()
      select.disabled = true
      const current = run
      try {
        const res = await call('/privacy', { method: 'PUT', body: { [key]: value } })
        if (current !== run) return
        const next = res.ok ? readPrivacy(res.data) : null
        if (next) {
          saved = { ...saved, [key]: next[key] }
          select.value = next[key]
          return
        }
        select.value = before
        const err = res.ok ? { lost: false, text: s.privacy.failed } : failure(res, 'other')
        // общий «не получилось» заменяем точным: что именно вернули назад
        if (!err.lost) setText(privacyError, err.text === s.errors.generic ? s.privacy.failed : err.text)
      } catch (err) {
        if (current !== run) return
        console.warn('account: приватность не сохранена', err)
        select.value = before
        setText(privacyError, s.errors.network)
      } finally {
        select.disabled = false
      }
    })
  }

  // ---- устройства ----

  const devList = q('[data-dev-list]')
  const devEmpty = q('[data-dev-empty]')
  const devError = q('[data-dev-error]')
  const othersBtn = q<HTMLButtonElement>('[data-dev-others]')
  const iconSources = new Map<string, HTMLElement>()
  root.querySelectorAll<HTMLElement>('[data-dev-icons] [data-platform]').forEach((el) => iconSources.set(el.dataset.platform ?? '', el))
  let devices: readonly SecurityDevice[] = []

  function deviceItem(d: SecurityDevice, now: number): HTMLLIElement {
    const li = document.createElement('li')
    li.className = 'device'

    const icon = document.createElement('span')
    icon.className = 'device__icon'
    const source = iconSources.get(d.platform) ?? iconSources.get('other')
    if (source) icon.append(...[...source.childNodes].map((n) => n.cloneNode(true)))

    const name = document.createElement('span')
    name.className = 'device__name'
    const title = document.createElement('span')
    title.textContent = d.name
    name.append(title)
    if (d.current) {
      const pill = document.createElement('span')
      pill.className = 'pill'
      pill.textContent = s.devices.thisOne
      name.append(pill)
    }

    const parts: string[] = []
    if (d.os && !d.name.includes(d.os)) parts.push(d.os)
    if (!d.current && d.lastSeenAt !== null) {
      parts.push(s.devices.seen.replace('{when}', lastSeenLabel(d.lastSeenAt, now, s.lang, s.devices.when)))
    }
    const meta = document.createElement('p')
    meta.className = 'device__meta'
    meta.textContent = parts.join(' · ')
    meta.hidden = parts.length === 0

    const text = document.createElement('span')
    text.className = 'device__text'
    text.append(name, meta)

    const out = document.createElement('button')
    out.type = 'button'
    out.className = 'btn btn--ghost device__out'
    out.textContent = s.devices.signOut
    out.addEventListener('click', () => void signOut(d, out))

    li.append(icon, text, out)
    return li
  }

  function renderDevices(): void {
    const now = Date.now()
    devList?.replaceChildren(...devices.map((d) => deviceItem(d, now)))
    show(devEmpty, devices.length === 0)
    show(othersBtn, devices.some((d) => !d.current))
  }

  async function reloadDevices(): Promise<void> {
    const current = run
    const res = await call('/devices')
    if (current !== run) return
    if (res.ok) {
      const list = readDevices(res.data)
      if (list) {
        devices = list
        return renderDevices()
      }
    }
    const err = failure(res, 'other')
    if (!err.lost) setText(devError, err.text)
  }

  /** Запрос про устройства: пока идёт — кнопки заперты; успех — список перечитан, ошибка — строка под списком. */
  async function changeDevices(request: () => Promise<Reply>, onDone: () => Promise<void>): Promise<void> {
    const buttons = [...root.querySelectorAll<HTMLButtonElement>('[data-dev-list] button, [data-dev-others]')]
    buttons.forEach((b) => (b.disabled = true))
    setText(devError, '')
    const current = run
    try {
      const res = await request()
      if (current !== run) return
      if (res.ok) return await onDone()
      const err = failure(res, 'other')
      if (!err.lost) setText(devError, err.text)
    } catch (err) {
      if (current !== run) return
      console.warn('account: устройства не изменены', err)
      setText(devError, s.errors.network)
    } finally {
      buttons.forEach((b) => (b.disabled = false))
    }
  }

  async function signOut(d: SecurityDevice, button: HTMLButtonElement): Promise<void> {
    const label = button.textContent
    button.textContent = s.devices.signingOut
    await changeDevices(
      () => call(`/devices/${encodeURIComponent(d.id)}`, { method: 'DELETE' }),
      // выход из своей сессии стёр cookie — дальше только вход
      async () => (d.current ? hooks.onSignedOut() : reloadDevices()),
    )
    if (button.isConnected) button.textContent = label
  }

  othersBtn?.addEventListener('click', () => void changeDevices(() => call('/devices/revoke-others', { method: 'POST' }), reloadDevices))

  // ---- удалить аккаунт ----

  const delOpenRow = q('[data-del-open-row]')
  const delOpen = q<HTMLButtonElement>('[data-del-open]')
  const delForm = q<HTMLFormElement>('[data-del-form]')
  const delNickLabel = q('[data-del-nick-label]')
  const delPasswordRow = q('[data-del-password-row]')
  const delSubmit = q<HTMLButtonElement>('[data-del-submit]')
  const delError = q('[data-del-error]')
  const delDeep = q('[data-del-deep]')

  function renderDelete(): void {
    setText(delDeep, account ? deleteDeepNote(account.deep, Date.now(), s.lang, s.danger.deepNote) : '')
    if (delNickLabel) delNickLabel.textContent = s.danger.nickLabel.replace('{name}', account?.username ?? '')
    show(delPasswordRow, account?.hasPassword === true)
    syncDeleteButton()
  }

  /** Кнопка живая, только когда ник совпал. Пароль проверяет сервер, пустой — ловим при отправке. */
  function syncDeleteButton(): void {
    if (delSubmit) delSubmit.disabled = !account || !nickMatches(field(delForm, 'nick')?.value ?? '', account.username)
  }

  function closeDelete(): void {
    delForm?.reset()
    setText(delError, '')
    show(delForm, false)
    show(delOpenRow, true)
    syncDeleteButton()
  }

  delOpen?.addEventListener('click', () => {
    show(delOpenRow, false)
    show(delForm, true)
    syncDeleteButton()
    field(delForm, 'nick')?.focus()
  })
  q('[data-del-cancel]')?.addEventListener('click', () => {
    closeDelete()
    delOpen?.focus()
  })
  field(delForm, 'nick')?.addEventListener('input', syncDeleteButton)

  delForm?.addEventListener('submit', async (e) => {
    e.preventDefault()
    const nick = field(delForm, 'nick')
    const password = field(delForm, 'password')
    if (!account || !delSubmit || !nick || !password) return
    if (!nickMatches(nick.value, account.username)) return
    setText(delError, '')
    if (account.hasPassword && !password.value) {
      setText(delError, s.danger.needPassword)
      return password.focus()
    }
    const label = delSubmit.textContent
    delSubmit.disabled = true
    delSubmit.textContent = s.danger.deleting
    const current = run
    try {
      const payload = account.hasPassword ? { username: nick.value, password: password.value } : { username: nick.value }
      const res = await call('/account', { method: 'DELETE', body: payload })
      if (current !== run) return
      if (res.ok) {
        delForm.reset()
        return hooks.onSignedOut(s.danger.deleted)
      }
      const err = failure(res, 'delete')
      if (!err.lost) setText(delError, err.text)
    } catch (err) {
      if (current !== run) return
      console.warn('account: аккаунт не удалён', err)
      setText(delError, s.errors.network)
    } finally {
      delSubmit.textContent = label
      syncDeleteButton()
    }
  })

  // ---- загрузка ----

  async function load(): Promise<void> {
    const me = ++run
    showState('loading')
    try {
      const [meRes, privacyRes, devRes] = await Promise.all([call('/me'), call('/privacy'), call('/devices')])
      if (me !== run) return
      const lost = [meRes, privacyRes, devRes].some((r) => !r.ok && securityErrorKey(r.status, r.data) === 'unauthorized')
      if (lost) return hooks.onSessionLost()
      const nextAccount = meRes.ok ? readMeAccount(meRes.data) : null
      const nextPrivacy = privacyRes.ok ? readPrivacy(privacyRes.data) : null
      const nextDevices = devRes.ok ? readDevices(devRes.data) : null
      if (!nextAccount || !nextPrivacy || !nextDevices) {
        throw new Error(`security: me ${meRes.status}, privacy ${privacyRes.status}, devices ${devRes.status}`)
      }
      account = nextAccount
      saved = nextPrivacy
      devices = nextDevices
      renderPassword()
      renderTelegram()
      renderPrivacy()
      renderDevices()
      renderDelete()
      showState('body')
    } catch (err) {
      console.warn('account: безопасность не загрузилась', err)
      if (me === run) showState('failed')
    }
  }

  q('[data-sec-retry]')?.addEventListener('click', () => void load())

  function reset(): void {
    run++
    tgRun++
    account = null
    saved = {}
    for (const select of selects) select.selectedIndex = -1
    devices = []
    clearFlash()
    closePassword(false)
    setText(tgStatus, '')
    setText(tgUrl, '')
    tgOpen?.removeAttribute('href')
    setText(tgWhy, '')
    setText(tgError, '')
    setText(privacyError, '')
    setText(devError, '')
    show(tgWait, false)
    if (tgLinkBtn) tgLinkBtn.disabled = false
    devList?.replaceChildren()
    setText(delDeep, '')
    setText(delNickLabel, '')
    closeDelete()
    showState('loading')
  }

  return { load, reset }
}
