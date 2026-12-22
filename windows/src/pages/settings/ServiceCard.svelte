<script module lang="ts">
  import type { ServiceId } from '../../lib/services'

  /** Общая на все карточки «занятость»: пока идёт вход или проверка ключа, кнопки остальных тоже ждут. */
  export interface ServiceLock {
    /** Вход в браузере/окне идёт у этого сервиса. */
    waiting: ServiceId | null
    /** Проверяются ключи этого сервиса. */
    busy: ServiceId | null
    /** Код для страницы входа (событие `login:code`), пока ждём вход. */
    code: { service: string; code: string; url: string } | null
  }

  export const FREE_LOCK: ServiceLock = Object.freeze({ waiting: null, busy: null, code: null })
</script>

<script lang="ts">
  // Карточка сервиса в Настройки → Сервисы: шапка (значок, имя, статус, «Отключить»), вход в один клик
  // и ручной ввод ключей — всё из реестра lib/services.ts. Значения полей не уходят ни в ошибки, ни в
  // интерфейс: после успеха поля очищаются, ошибку показываем ту, что вернул Rust.
  import SourceIcon from '../../components/SourceIcon.svelte'
  import { t } from '../../lib/i18n.svelte'
  import { account } from '../../lib/account.svelte'
  import { firstArtists } from '../../lib/first-artists.svelte'
  import { api, errorText, type ServiceCheck, type ServiceState, type ServiceStatus } from '../../lib/api'
  import { ICONS } from '../../lib/service-icons'
  import { reducedMotion, xfade, slide } from '../../lib/motion'
  import { toast } from '../../lib/toast.svelte'
  import { LOGIN_NOTES, siteLoginWipeFailed, statusOf, subscriptionLabel, type ServiceInfo } from '../../lib/services'

  let {
    info,
    managed = false,
    checking = false,
    offlineMode = false,
    check,
    state: current,
    onchange,
    lock = $bindable(FREE_LOCK),
  }: {
    info: ServiceInfo
    managed?: boolean
    checking?: boolean
    offlineMode?: boolean
    check?: ServiceCheck
    state: ServiceState | ServiceStatus | null
    /** Новый статус после входа, ключей или отключения (родитель кладёт его к себе, как раньше). */
    onchange: (next: ServiceStatus) => void
    lock?: ServiceLock
  } = $props()

  const DISCONNECTED: ServiceStatus = Object.freeze({ connected: false, name: null, avatar_url: null })

  const blankValues = (): Record<string, string> => Object.fromEntries(info.keyFields.map((f) => [f.name, '']))

  let values = $state<Record<string, string>>(blankValues())
  let err = $state<string | null>(null)
  /** Ручной ввод ключей раскрыт. */
  let manual = $state(false)

  const isConnected = $derived(!!current?.connected)
  let expanded = $state(false)
  const compact = $derived(managed && isConnected)
  const codeHttp = $derived(!check?.ok && !check?.cert ? check?.error?.match(/\bHTTP (\d{3})\b/)?.[1] : undefined)
  const renew = $derived(!offlineMode && !checking && codeHttp === '401')
  const report = $derived.by(() => {
    if (offlineMode) return t('Нет сети')
    if (!isConnected) return ''
    if (checking) return t('Проверяю…')
    if (!check) return ''
    if (renew) return t('Нужно обновить вход')
    if (codeHttp === '402') return t('Нужна подписка сервиса (HTTP {code})', { code: 402 })
    if (check.ok) {
      const sec = (check.ms / 1000).toFixed(1)
      return check.stream === true ? t('Работает, поток открывается · {sec} с', { sec })
        : t('Поиск работает, поток не проверен · {sec} с', { sec })
    }
    return check.stream === false ? t('Поиск работает, поток не открылся: {error}', { error: errorText(check.error) })
      : errorText(check.error)
  })
  function toggleManagement() {
    expanded = !expanded
    if (!expanded) {
      manual = false
      values = blankValues()
    }
  }
  const accountName = $derived(current ? ('account_name' in current ? current.account_name : current.name) : null)
  const planLabel = $derived(subscriptionLabel(info.id, current))
  const statusText = $derived(
    isConnected ? (accountName ? t(info.status.connectedAs, { name: accountName }) : t(info.status.connected)) : t(info.status.disconnected),
  )
  const relogin = $derived(info.reloginLabel !== null && (info.reloginWhen === 'named' ? !!accountName : isConnected))
  const canLogin = $derived(info.caps.login && info.loginLabel !== null)
  const canKey = $derived(info.caps.key && info.keyFields.length > 0)
  const loginText = $derived(
    lock.waiting === info.id ? t(info.loginBusyLabel ?? '') : relogin ? t(info.reloginLabel ?? '') : t(info.loginLabel ?? ''),
  )
  const submitText = $derived(
    lock.busy === info.id ? t('Проверяю…') : isConnected && info.keyReplaceLabel ? t(info.keyReplaceLabel) : t('Подключить'),
  )
  const missingRequired = $derived(info.keyFields.some((f) => !f.optional && !(values[f.name] ?? '').trim()))
  const code = $derived(lock.waiting === info.id && lock.code?.service === info.key ? lock.code : null)
  /** Заметка под входом (у Spotify — «Premium не нужен»), пока сервис не подключён. */
  const loginNote = $derived(LOGIN_NOTES[info.id] ?? null)
  const iconSize = $derived(ICONS[info.id]?.cardSize ?? 24)

  /** Раскрытие: как раньше slide, при «Меньше движения» — только прозрачность. */
  function reveal(node: Element, params: { duration: number }) {
    return reducedMotion() ? xfade(node, params) : slide(node, params)
  }

  async function copyCode() {
    if (!code) return
    try {
      await navigator.clipboard.writeText(code.code)
      toast.show(t('Код скопирован'))
    } catch {
      toast.show(t('Не получилось скопировать'))
    }
  }

  function cancelLogin() {
    void api.cancelLogin().catch(() => {})
  }

  async function login() {
    lock = { ...lock, waiting: info.id }
    err = null
    const change = firstArtists.beginServiceChange(account.user?.id ?? null, info.id)
    try {
      const next = await api.loginService(info.key)
      if (next.connected) firstArtists.serviceEvent(change, true)
      onchange(next)
    } catch (e) {
      err = errorText(e)
    } finally {
      firstArtists.cancelServiceChange(change)
      lock = { ...lock, waiting: null, code: null }
    }
  }

  async function connectKey(e: SubmitEvent) {
    e.preventDefault()
    lock = { ...lock, busy: info.id }
    err = null
    const change = firstArtists.beginServiceChange(account.user?.id ?? null, info.id)
    try {
      const next = await api.connectServiceKey(info.id, { ...values })
      // An anonymous SoundCloud client ID alone is not a successful sign-in.
      if (next.connected) firstArtists.serviceEvent(change, info.id !== 'sc' || Boolean(values.oauth_token?.trim()))
      onchange(next)
      values = blankValues()
    } catch (e2) {
      err = errorText(e2)
    } finally {
      firstArtists.cancelServiceChange(change)
      lock = { ...lock, busy: null }
    }
  }

  /** Идёт «Отключить» или «Другой аккаунт»: ключи и вход на сайте ещё стираются, вторую операцию не начинаем. */
  let busy = $state(false)

  /** Отключить и стереть вход на сайте сервиса. `true` — всё стёрто; ошибка — тост с причиной (что именно упало — по статусу). */
  async function wipe(): Promise<boolean> {
    const change = firstArtists.beginServiceChange(account.user?.id ?? null, info.id)
    try {
      await api.disconnectService(info.key)
      firstArtists.serviceEvent(change, false)
      onchange(DISCONNECTED)
      return true
    } catch (e) {
      // ключи могли уже стереться, а вход на сайте — нет: показываем то, что есть на самом деле
      const real = await api.servicesStatus().then((s) => statusOf(s, info)).catch(() => null)
      if (real) {
        if (!real.connected) firstArtists.serviceEvent(change, false)
        onchange(real)
      }
      const reason = errorText(e)
      toast.show(siteLoginWipeFailed(real)
        ? t('Не удалось стереть вход на сайте: {reason}', { reason })
        : t('Не удалось отключить: {reason}', { reason }))
      return false
    } finally {
      firstArtists.cancelServiceChange(change)
    }
  }

  async function disconnect() {
    if (busy) return
    busy = true
    try {
      await wipe()
    } finally {
      busy = false
    }
  }

  /** Другой аккаунт: отключить, стереть вход на сайте и сразу открыть окно входа на чистой странице. */
  async function otherAccount() {
    if (busy) return
    busy = true
    let cleared = false
    try {
      cleared = await wipe()
    } finally {
      busy = false
    }
    if (cleared) await login()
  }
</script>

<section class="svc" class:managed>
  <header>
    <span class="logo {info.id}"><SourceIcon service={info.id} size={iconSize} plain /></span>
    <div>
      <h2>{t(info.name)}</h2>
      <p>{statusText}{#if planLabel} · {t(planLabel)}{/if}</p>
      {#if report}<p role="status">{report}</p>{/if}
    </div>
    {#if isConnected && !managed}
      {#if canLogin}
        <button class="ghost" disabled={busy || lock.waiting !== null} onclick={otherAccount}>{t('Другой аккаунт')}</button>
      {/if}
      <button class="ghost" disabled={busy} onclick={disconnect}>{t('Отключить')}</button>
    {/if}
  </header>

  {#if compact}
    <div class="one">
      {#if renew && canLogin}
        <button class="primary big" disabled={busy || lock.waiting !== null || lock.busy !== null} onclick={login}>{loginText}</button>
      {/if}
      <button class="ghost" aria-expanded={expanded} disabled={busy || lock.waiting !== null || lock.busy !== null} onclick={toggleManagement}>{t('Управлять')}</button>
    </div>
  {/if}
  {#if (!compact || expanded) && (canLogin || canKey || compact)}
    <div class="one">
      {#if compact}
        {#if canLogin}
          {#if !renew}<button class="ghost" disabled={busy || lock.waiting !== null || lock.busy !== null} onclick={login}>{loginText}</button>{/if}
          <button class="ghost" disabled={busy || lock.waiting !== null || lock.busy !== null} onclick={otherAccount}>{t('Другой аккаунт')}</button>
        {/if}
        <button class="ghost" disabled={busy || lock.waiting !== null || lock.busy !== null} onclick={disconnect}>{t('Отключить')}</button>
      {:else if canLogin}
        <button class="primary big" disabled={lock.waiting !== null} onclick={login}>{loginText}</button>
      {/if}
      {#if canKey}
        <button class="toggle" class:on={manual} onclick={() => (manual = !manual)}>{t('Вручную')}</button>
      {/if}
    </div>
  {/if}
  {#if loginNote && !isConnected}<p class="note">{t(loginNote)}</p>{/if}
  {#if code}
    <!-- вход в браузере по умолчанию: код вводится на странице сервиса, токен Sonar заберёт сам -->
    <div class="device" transition:reveal={{ duration: 220 }}>
      <p>{t('В браузере открылась страница Яндекса. Войди и введи код:')}</p>
      <button class="code" title={t('Скопировать код')} onclick={copyCode}>{code.code}</button>
      <div class="device-actions">
        <button class="ghost" onclick={() => code && api.openUrl(code.url)}>{t('Открыть страницу снова')}</button>
        <button class="ghost" onclick={cancelLogin}>{t('Отмена')}</button>
      </div>
    </div>
  {/if}
  {#if err && !manual}<p class="error">{err}</p>{/if}
  {#if manual && canKey && (!compact || expanded)}
    <div transition:reveal={{ duration: 260 }}>
      <form onsubmit={connectKey}>
        {#each info.keyFields as f (f.name)}
          <label>
            <span>{t(f.label)}{#if f.optional}{' '}<em>{t('необязательно')}</em>{/if}</span>
            <input
              bind:value={values[f.name]}
              type={f.secret ? 'password' : 'text'}
              placeholder={f.placeholder ? t(f.placeholder) : undefined}
              autocomplete="off"
              spellcheck="false"
              required={!f.optional}
            />
          </label>
        {/each}
        {#if info.keyHint}
          <p class="hint">{#each info.keyHint as part, i (i)}{#if 'code' in part}<code>{part.code}</code>{:else if 'text' in part}{t(part.text)}{:else}{part.raw}{/if}{/each}</p>
        {/if}
        {#if err}<p class="error">{err}</p>{/if}
        <button class="primary" disabled={lock.busy !== null || missingRequired}>{submitText}</button>
      </form>
    </div>
  {/if}
</section>

<style>
  .one {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 8px;
    margin-top: 16px;
  }
  .one button {
    max-width: 100%;
    min-height: 40px;
    height: auto;
    overflow-wrap: anywhere;
  }
  .primary.big {
    min-height: 40px;
    padding: 6px 20px;
  }
  .toggle {
    height: 40px;
    padding: 0 14px;
    border-radius: 12px;
    font-size: calc(13px * var(--fs, 1));
    font-weight: 600;
    color: var(--text-3);
    transition:
      color var(--fast) var(--ease),
      background var(--fast) var(--ease);
  }
  .toggle:hover,
  .toggle.on {
    color: var(--text);
    background: var(--hover);
  }
  /* ширину задаёт сетка карточек в Services.svelte (1–2 колонки по ширине панели) */
  .svc {
    min-width: 0;
    padding: 18px 20px 20px;
    border-radius: var(--radius-l);
    background: var(--plate);
    border: 1px solid var(--card-line);
    box-shadow: var(--sheen);
    transition: border-color var(--fast) var(--ease);
  }
  .managed {
    display: flex;
    flex-direction: column;
  }
  .managed header {
    align-items: flex-start;
    flex: 1;
  }
  .svc:hover {
    border-color: var(--border);
  }
  header {
    display: flex;
    align-items: center;
    gap: 14px;
  }
  header > div {
    flex: 1;
    min-width: 0;
  }
  h2 {
    overflow-wrap: anywhere;
    font-size: calc(17px * var(--fs, 1));
    font-weight: 700;
  }
  header p {
    overflow-wrap: anywhere;
    margin: 2px 0 0;
    font-size: calc(13px * var(--fs, 1));
    color: var(--text-3);
  }
  .logo {
    display: grid;
    place-items: center;
    width: 40px;
    height: 40px;
    border-radius: var(--radius-m);
    font-weight: 800;
    font-size: calc(13px * var(--fs, 1));
    background: var(--surface-3);
  }
  form {
    display: flex;
    flex-direction: column;
    gap: 12px;
    margin-top: 16px;
  }
  label {
    display: flex;
    flex-direction: column;
    gap: 6px;
  }
  label span {
    font-size: calc(13px * var(--fs, 1));
    font-weight: 600;
    color: var(--text-2);
  }
  em {
    font-style: normal;
    font-weight: 400;
    color: var(--text-3);
  }
  input {
    height: 40px;
    padding: 0 14px;
    border-radius: var(--radius-m);
    background: var(--surface-1);
    border: 1px solid var(--card-line);
    box-shadow: var(--sheen);
    color: var(--text);
    outline: none;
    user-select: text;
    transition: border-color var(--fast) var(--ease);
  }
  input:focus {
    border-color: var(--border-strong);
  }
  .note {
    margin: 10px 0 0;
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-3);
  }
  .hint {
    margin: 0;
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-3);
  }
  code {
    padding: 0 4px;
    border-radius: 4px;
    background: var(--surface-2);
    color: var(--text-2);
  }
  .error {
    margin: 0;
    font-size: calc(13px * var(--fs, 1));
    color: var(--danger);
  }
  .primary {
    align-self: flex-start;
    height: 38px;
    padding: 0 18px;
    border-radius: 999px;
    background: var(--accent);
    color: var(--accent-ink);
    font-weight: 700;
    transition: opacity var(--fast) var(--ease);
  }
  .primary:disabled {
    opacity: 0.4;
    cursor: default;
  }
  .ghost {
    height: 34px;
    padding: 0 14px;
    border-radius: 999px;
    border: 1px solid var(--border-strong);
    color: var(--text-2);
  }
  .ghost:hover {
    color: var(--text);
    background: var(--hover);
  }
  .device {
    display: flex;
    flex-direction: column;
    align-items: flex-start;
    gap: 10px;
    margin-top: 12px;
    padding: 14px;
    border-radius: var(--radius-l);
    background: var(--surface-2);
    border: 1px solid var(--card-line);
  }
  .device p {
    margin: 0;
    font-size: calc(13px * var(--fs, 1));
    color: var(--text-2);
  }
  .code {
    padding: 8px 16px;
    border-radius: var(--radius-m);
    background: var(--surface-3);
    font-family: var(--font-display);
    font-size: calc(26px * var(--fs, 1));
    font-weight: 700;
    letter-spacing: 0.18em;
    text-transform: uppercase;
    user-select: all;
    transition: transform var(--fast) var(--ease);
  }
  .code:active {
    transform: scale(0.97);
  }
  .device-actions {
    display: flex;
    gap: 8px;
  }
</style>
