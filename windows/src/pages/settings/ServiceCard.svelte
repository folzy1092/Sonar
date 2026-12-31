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
  // Карточка сервиса в Настройки → Сервисы: шапка (значок, имя, статус, тариф), вход в один клик
  // и ручной ввод ключей — всё из реестра lib/services.ts. Значения полей не уходят ни в ошибки, ни в
  // интерфейс: после успеха поля очищаются, ошибку показываем ту, что вернул Rust.
  import SourceIcon from '../../components/SourceIcon.svelte'
  import Switch from '../../components/settings/Switch.svelte'
  import { settings } from '../../lib/settings.svelte'
  import { t } from '../../lib/i18n.svelte'
  import { account } from '../../lib/account.svelte'
  import { firstArtists } from '../../lib/first-artists.svelte'
  import { offline } from '../../lib/offline.svelte'
  import { serviceErrorText } from '../../lib/service-error'
  import { api, errorText, type ServiceCheck, type ServiceState, type ServiceStatus } from '../../lib/api'
  import { ICONS } from '../../lib/service-icons'
  import { pop, reducedMotion, xfade, slide } from '../../lib/motion'
  import { toast } from '../../lib/toast.svelte'
  import { confirm } from '../../lib/confirm.svelte'
  import { LOGIN_NOTES, siteLoginWipeFailed, statusOf, type ServiceInfo } from '../../lib/services'

  let {
    info,
    state: current,
    pending = null,
    checking = false,
    check,
    onchange,
    lock = $bindable(FREE_LOCK),
  }: {
    info: ServiceInfo
    state: ServiceState | ServiceStatus | null
    pending?: string | null
    checking?: boolean
    check?: ServiceCheck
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
  let manage = $state(false)
  let busy = $state(false)
  const disabled = $derived(offline.on || !!pending || busy || lock.waiting !== null || lock.busy !== null)

  const isConnected = $derived(!!current?.connected)
  const accountName = $derived(current ? ('account_name' in current ? current.account_name : current.name) : null)
  const needsLogin = $derived(isConnected && current?.reauth_required === true)
  const plan = $derived(!isConnected || needsLogin || current?.premium == null ? null
    : info.id === 'ym' ? (current.premium ? t('Яндекс Плюс') : t('Без Плюса'))
    : current.premium ? t('Премиум') : t('Без Premium'))
  const statusText = $derived(
    pending ?? (needsLogin ? accountName : isConnected ? (accountName ? t(info.status.connectedAs, { name: accountName }) : t(info.status.connected)) : t(info.status.disconnected)),
  )
  const relogin = $derived(info.reloginLabel !== null && (info.reloginWhen === 'named' ? !!accountName : isConnected))
  const prominentLogin = $derived(!isConnected || !relogin || needsLogin)
  const canLogin = $derived(info.caps.login && info.loginLabel !== null)
  const canKey = $derived(info.caps.key && info.keyFields.length > 0)
  const loginText = $derived(
    lock.waiting === info.id ? t(info.loginBusyLabel ?? '') : relogin || needsLogin ? t(info.reloginLabel ?? '') : t(info.loginLabel ?? ''),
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

  async function reopenLogin() {
    const loginCode = code
    if (!loginCode || offline.on) return
    try {
      await api.openUrl(loginCode.url)
    } catch {
      if (code === loginCode) toast.show(offline.on ? t('Недоступно в офлайне') : t('Не получилось открыть ссылку'))
    }
  }

  function cancelLogin() {
    void api.cancelLogin().catch(() => {})
  }

  function closeControls() {
    manage = false
    manual = false
    values = blankValues()
    err = null
  }

  async function login() {
    if (disabled) return
    lock = { ...lock, waiting: info.id }
    err = null
    const change = firstArtists.beginServiceChange(account.user?.id ?? null, info.id)
    try {
      const next = await api.loginService(info.key)
      if (next.connected) firstArtists.serviceEvent(change, true)
      onchange(next)
      closeControls()
    } catch (e) {
      err = errorText(e)
    } finally {
      firstArtists.cancelServiceChange(change)
      lock = { ...lock, waiting: null, code: null }
    }
  }

  async function connectKey(e: SubmitEvent) {
    e.preventDefault()
    if (disabled || !manual || missingRequired) return
    lock = { ...lock, busy: info.id }
    err = null
    const change = firstArtists.beginServiceChange(account.user?.id ?? null, info.id)
    try {
      const next = await api.connectServiceKey(info.id, { ...values })
      // An anonymous SoundCloud client ID alone is not a successful sign-in.
      if (next.connected) firstArtists.serviceEvent(change, info.id !== 'sc' || Boolean(values.oauth_token?.trim()))
      onchange(next)
      closeControls()
    } catch (e2) {
      err = errorText(e2)
    } finally {
      firstArtists.cancelServiceChange(change)
      lock = { ...lock, busy: null }
    }
  }

  /** Отключить и стереть вход на сайте сервиса. `true` — всё стёрто; ошибка — тост с причиной (что именно упало — по статусу). */
  async function wipe(): Promise<boolean> {
    const change = firstArtists.beginServiceChange(account.user?.id ?? null, info.id)
    try {
      await api.disconnectService(info.key)
      firstArtists.serviceEvent(change, false)
      onchange(DISCONNECTED)
      closeControls()
      return true
    } catch (e) {
      // ключи могли уже стереться, а вход на сайте — нет: показываем то, что есть на самом деле
      const real = await api.servicesStatus().then((s) => statusOf(s, info)).catch(() => null)
      if (real) {
        if (!real.connected) firstArtists.serviceEvent(change, false)
        onchange(real)
        if (!real.connected) closeControls()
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
    if (disabled || !isConnected) return
    if (!await confirm.ask({ title: `${t('Отключить')}: ${t(info.name)}?`, yes: t('Отключить'), no: t('Отмена'), danger: true })) return
    if (disabled || !isConnected) return
    busy = true
    try {
      await wipe()
    } finally {
      busy = false
    }
  }

  /** Другой аккаунт: отключить, стереть вход на сайте и сразу открыть окно входа на чистой странице. */
  async function otherAccount() {
    if (disabled || !isConnected) return
    if (!await confirm.ask({ title: `${t('Другой аккаунт')}: ${t(info.name)}?`, yes: t('Другой аккаунт'), no: t('Отмена') })) return
    if (disabled || !isConnected) return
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

<section class="svc" aria-label={t(info.name)}>
  <header>
    <span class="logo {info.id}"><SourceIcon service={info.id} size={iconSize} plain /></span>
    <div>
      <div class="identity">
        <h2>{t(info.name)}</h2>
        {#if plan}<span class="pill" transition:pop>{plan}</span>{/if}
      </div>
      {#if statusText}<p>{statusText}</p>{/if}
      {#if needsLogin}<p role="status">{t('Нужно войти заново')}</p>{/if}
    </div>
  </header>

  {#if checking}
    <p class="result" role="status">{t('Проверяю…')}</p>
  {:else if check && isConnected}
    {@const sec = (check.ms / 1000).toFixed(1)}
    <p class="result" role="status">
      {#if check.ok}
        {#if !info.caps.stream}
          {t('Поиск работает. Sonar ищет звук в других сервисах · {sec} с', { sec })}
        {:else if check.stream === true}
          {t('Поиск работает. Ссылка на поток получена · {sec} с', { sec })}
        {:else}
          {t('Поиск работает. Поток не проверяли · {sec} с', { sec })}
        {/if}
      {:else}
        {@const error = check.error ? serviceErrorText(check.error, 'list') : t('Не удалось проверить')}
        {check.stream === false ? t('Поиск работает, поток не открылся: {error}', { error }) : error}
        {#if check.cert}
          {t('Ошибка сертификата. Проверь VPN или антивирус: они могут подменять сертификаты')}
        {/if}
      {/if}
    </p>
  {/if}
  {#if !pending && (canLogin || canKey || isConnected)}
    <div class="actions">
      <div class="one" class:single={isConnected && !prominentLogin}>
        {#if canLogin && prominentLogin}
          <button class="primary" {disabled} onclick={login}>{loginText}</button>
        {/if}
        {#if isConnected}
          <button class="ghost" class:on={manage} aria-expanded={manage} {disabled} onclick={() => manage ? closeControls() : manage = true}>{t('Управлять')}</button>
        {:else if canKey}
          <button class="ghost" class:on={manual} aria-expanded={manual} {disabled} onclick={() => (manual = !manual)}>{t('Вручную')}</button>
        {/if}
      </div>
      {#if isConnected && manage}
        <div class="one">
          {#if canLogin && !prominentLogin}
            <button class="ghost" {disabled} onclick={login}>{loginText}</button>
          {/if}
          {#if canKey}
            <button class="ghost" class:on={manual} aria-expanded={manual} {disabled} onclick={() => (manual = !manual)}>{t('Вручную')}</button>
          {/if}
          {#if canLogin}
            <button class="ghost" {disabled} onclick={otherAccount}>{t('Другой аккаунт')}</button>
          {/if}
          <button class="ghost" {disabled} onclick={disconnect}>{t('Отключить')}</button>
        </div>
      {/if}
    </div>
  {/if}
  {#if loginNote && !pending && !isConnected}<p class="note">{t(loginNote)}</p>{/if}
  {#if code}
    <!-- вход в браузере по умолчанию: код вводится на странице сервиса, токен Sonar заберёт сам -->
    <div class="device" transition:reveal={{ duration: 220 }}>
      <p>{t('В браузере открылась страница Яндекса. Войди и введи код:')}</p>
      <button class="code" title={t('Скопировать код')} onclick={copyCode}>{code.code}</button>
      <div class="device-actions">
        <button class="ghost" disabled={offline.on} onclick={reopenLogin}>{t('Открыть страницу снова')}</button>
        <button class="ghost" onclick={cancelLogin}>{t('Отмена')}</button>
      </div>
    </div>
  {/if}
  {#if err && !manual}<p class="error">{err}</p>{/if}
  {#if manual && canKey}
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
        <button class="primary" disabled={disabled || missingRequired}>{submitText}</button>
      </form>
    </div>
  {/if}
  {#if info.id === 'ym'}
    <Switch title={t('Цензурить треки')} hint={t('Предпочитать отмеченную чистую версию Яндекса при воспроизведении из сети.')}
      on={settings.get('service.yandex.censor_tracks')} disabled={offline.on}
      onchange={value => settings.set('service.yandex.censor_tracks', value)} />
  {/if}
</section>

<style>
  .actions {
    margin-top: auto;
    padding-top: 16px;
  }
  .single {
    justify-items: start;
  }
  .one + .one {
    margin-top: 8px;
  }
  .one {
    display: grid;
    grid-template-columns: repeat(2, minmax(0, 1fr));
    align-items: stretch;
    gap: 8px;
  }
  .one > button {
    min-height: 36px;
    height: auto;
    padding: 7px 10px;
    text-align: center;
    font-size: calc(13px * var(--fs, 1));
    font-weight: 600;
    overflow-wrap: anywhere;
  }
  .ghost.on {
    color: var(--text);
    background: var(--hover);
  }
  .ghost:disabled {
    opacity: .5;
    cursor: default;
  }
  /* ширину задаёт сетка карточек в Services.svelte (1–2 колонки по ширине панели) */
  .svc {
    display: flex;
    flex-direction: column;
    min-width: 0;
    padding: 18px 20px 20px;
    border-radius: var(--radius-l);
    background: var(--plate);
    border: 1px solid var(--card-line);
    box-shadow: var(--sheen);
    transition: border-color var(--fast) var(--ease);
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
  .identity {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 6px;
  }
  h2 {
    overflow-wrap: anywhere;
    font-size: calc(17px * var(--fs, 1));
    font-weight: 700;
  }
  .pill {
    display: inline-block;
    overflow-wrap: anywhere;
    padding: 2px 8px;
    border-radius: 999px;
    background: var(--surface-3);
    color: var(--text-2);
    font-size: calc(11px * var(--fs, 1));
    font-weight: 700;
    vertical-align: middle;
  }
  header p,
  .result {
    margin: 2px 0 0;
    font-size: calc(13px * var(--fs, 1));
    color: var(--text-2);
    overflow-wrap: anywhere;
  }
  .result {
    margin-top: 10px;
    font-variant-numeric: tabular-nums;
  }
  .logo {
    display: grid;
    place-items: center;
    flex: none;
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
  .ghost:hover:not(:disabled) {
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
