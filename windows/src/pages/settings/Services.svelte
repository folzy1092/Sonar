<script lang="ts">
  import { isMac } from '../../lib/desktop-platform'
  // Сервисы: вход в один клик (ключи Sonar забирает сам — login.rs): Яндекс — в браузере по умолчанию
  // по коду (Sonar показывает код и открывает ya.ru/device), SoundCloud — окном входа SoundCloud; или
  // вручную (ключи/токен). Хранятся в Диспетчере учётных данных Windows (Rust, keyring), в интерфейс
  // обратно не отдаются. Карточки — из реестра (lib/services.ts, только реализованные), сама карточка —
  // ServiceCard.svelte.
  import { onMount } from 'svelte'
  import Icon from '../../components/Icon.svelte'
  import ServiceCard, { FREE_LOCK, type ServiceLock } from './ServiceCard.svelte'
  import { t } from '../../lib/i18n.svelte'
  import { api, errorText, onServicesChanged, onSoundCloudRelogin, type ServiceCheck, type ServiceStatus, type ServicesStatus } from '../../lib/api'
  import { slide } from '../../lib/motion'
  import { ACCOUNT_SERVICES, statusOf, type ServiceInfo } from '../../lib/services'
  import { listen } from '@tauri-apps/api/event'
  import { isTauri } from '../../lib/tauri'
  import { cascade } from '../../lib/cascade'
  import { offline } from '../../lib/offline.svelte'
  import CatalogServiceCard from './CatalogServiceCard.svelte'
  import { serverApi } from '../../lib/server-api'
  import { account } from '../../lib/account.svelte'
  import { settings } from '../../lib/settings.svelte'
  import type { CatalogCapabilities } from '../../lib/catalog-capabilities'

  let status = $state<ServicesStatus | null>(null)
  let loadError = $state<string | null>(null)
  let lock = $state<ServiceLock>(FREE_LOCK)

  import { sonarProbe } from '../../lib/sonar-probe'
  let routeSummary = $state<string | null>(null)
  let checking = $state(false)
  let checks = $state<ServiceCheck[] | null>(null)
  let checkError = $state<string | null>(null)

  // Проверка относится к тому набору подключений, на котором её запустили.
  let checkVersion = 0
  let statusVersion = 0

  function resetCheck() {
    ++checkVersion
    checks = null
    checkError = null
    routeSummary = null
    checking = false
  }

  $effect(() => {
    if (offline.on) resetCheck()
  })

  async function runCheck() {
    if (checking || offline.on || !status) return
    resetCheck()
    const version = checkVersion
    const active = () => version === checkVersion && !offline.on
    checking = true
    const route = sonarProbe().then(issue => {
      if (active()) routeSummary = issue ?? 'Sonar доступен с этого устройства.'
    })
    try {
      const rows = await api.checkServices()
      if (active()) checks = rows
    } catch (e) {
      if (active()) checkError = errorText(e)
    } finally {
      await route
      if (active()) checking = false
    }
  }

  let catalogCaps = $state<CatalogCapabilities | null>(null)
  let catalogFailed = $state(false)
  let catalogLoading = $state(false)
  let catalogRevision = $state(0)
  $effect(() => {
    const scope = settings.verifiedProfileStamp()
    void catalogRevision
    catalogCaps = null
    catalogFailed = false
    catalogLoading = false
    if (!scope || offline.on) return
    let current = true
    catalogLoading = true
    void serverApi<CatalogCapabilities>('GET', 'catalog/capabilities', undefined, scope).then(next => {
      if (current && !offline.on && settings.verifiedProfileStamp() === scope) catalogCaps = next
    }).catch(() => {
      if (current && !offline.on && settings.verifiedProfileStamp() === scope) catalogFailed = true
    }).finally(() => { if (current) catalogLoading = false })
    return () => { current = false }
  })

  function update(info: ServiceInfo, next: ServiceStatus) {
    ++statusVersion
    resetCheck()
    status = { ...status!, [info.key]: next }
  }

  onMount(() => {
    if (!isTauri) return
    const off = listen<{ service: string; code: string; url: string }>('login:code', (e) => {
      lock = { ...lock, code: { service: e.payload.service, code: e.payload.code, url: e.payload.url } }
    })
    return () => void off.then((f) => f())
  })

  async function loadStatus() {
    const version = ++statusVersion
    resetCheck()
    loadError = null
    try {
      const next = await api.servicesStatus()
      if (version === statusVersion) status = next
    } catch (e) {
      if (version === statusVersion) loadError = errorText(e)
    }
  }

  onMount(() => {
    void loadStatus()
    const off = onServicesChanged(() => void loadStatus())
    const scOff = onSoundCloudRelogin(() => void loadStatus())
    return () => { off(); scOff() }
  })
</script>

{#if loadError}
  <p class="note" role="status">{loadError} <button class="run press" onclick={loadStatus}>{t('Повторить')}</button></p>
{/if}

{#if offline.on}
  <p class="offline"><Icon name="wifiOff" size={16} /> {t('Недоступно в офлайне')} — {t('вход в сервисы работает только с сетью.')}</p>
{/if}

<!-- офлайн: карточки видны, но не нажимаются — вход и проверка ключей ходят в сеть -->
<div class="cards" use:cascade={ACCOUNT_SERVICES.length}>
  {#each ACCOUNT_SERVICES as s (s.id)}
    {@const current = statusOf(status, s)}
    <ServiceCard
      info={s}
      state={current}
      pending={!current ? (status || loadError ? t('Не удалось проверить') : t('Загрузка…')) : null}
      checking={checking && !checks && !!current?.connected}
      check={checks?.find(row => row.service === s.key)}
      onchange={(next) => update(s, next)}
      bind:lock
    />
  {/each}
  {#each (['apple', 'deezer', 'vk'] as const) as provider (provider)}
    <CatalogServiceCard {provider} capabilities={catalogCaps?.providers?.[provider]} pending={offline.on ? t('Недоступно в офлайне') : !account.user ? t('catalog::Войди в Sonar, чтобы открыть каталог.') : catalogLoading ? t('Загрузка…') : catalogFailed ? t('Не удалось проверить') : null} />
  {/each}
</div>
{#if catalogFailed && !offline.on}<p class="note" role="status">{t('Не удалось проверить')} <button class="run press" onclick={() => ++catalogRevision}>{t('Повторить')}</button></p>{/if}

<section class="check">
  <div class="check-head">
    <span>
      <b>{t('Проверка сервисов')}</b>
      <small>{t('Проверим поиск в каталоге и по возможности запросим ссылку на поток. Музыка не заиграет.')}</small>
    </span>
    <button class="run press" disabled={checking || offline.on || !status} onclick={runCheck}>
      <Icon name="refresh" size={15} />
      {checking ? t('Проверяю…') : t('Проверить')}
    </button>
  </div>
  {#if routeSummary}<p class="muted" role="status">{t(routeSummary)}</p>{/if}
  {#if checkError}
    <p class="bad" transition:slide={{ duration: 180 }}>{checkError}</p>
  {:else if checks && checks.length === 0}
    <p class="muted" transition:slide={{ duration: 180 }}>{t('Ни один сервис не подключён')}</p>
  {/if}
</section>

<p class="safe"><Icon name="key" size={16} /> {isMac ? t('Вход проходит на сайте сервиса. Sonar не видит пароль и хранит ключи в Связке ключей macOS.') : t('Вход идёт на сайте самого сервиса, Sonar пароль не видит. Ключи хранятся в Диспетчере учётных данных Windows и никуда не отправляются.')}</p>

<style>
  /* карточки сервисов — сетка: одна колонка в узкой панели, две — в широкой */
  .cards {
    display: grid;
    grid-template-columns: repeat(auto-fill, minmax(min(100%, 420px), 1fr));
    align-items: stretch;
    gap: 12px;
    margin-bottom: 14px;
  }
  .offline {
    display: flex;
    align-items: center;
    gap: 8px;
    margin: 0 0 12px;
    color: var(--text-2);
    font-size: calc(13px * var(--fs, 1));
  }
  .safe {
    display: flex;
    align-items: center;
    gap: 8px;
    color: var(--text-3);
    font-size: calc(12px * var(--fs, 1));
  }
  .note {
    color: var(--text-3);
  }
  .check {
    margin-bottom: 14px;
    padding: 14px 16px;
    border-radius: 16px;
    background: var(--plate);
    border: 1px solid var(--card-line);
  }
  .check-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    flex-wrap: wrap;
    gap: 16px;
  }
  .check-head span {
    flex: 1 1 260px;
    overflow-wrap: anywhere;
    display: flex;
    flex-direction: column;
    gap: 2px;
    min-width: 0;
  }
  .check-head b {
    font-size: calc(14px * var(--fs, 1));
    font-weight: 600;
  }
  .check-head small,
  .muted {
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-3);
  }
  .run {
    flex: none;
    display: inline-flex;
    align-items: center;
    gap: 8px;
    height: 32px;
    padding: 0 12px;
    border-radius: 10px;
    background: var(--surface-3);
    color: var(--text);
    font-size: calc(13px * var(--fs, 1));
    font-weight: 600;
    transition:
      background var(--fast) var(--ease),
      opacity var(--fast) var(--ease);
  }
  .run:hover:not(:disabled) {
    background: var(--hover);
  }
  .run:disabled {
    opacity: 0.6;
  }
  .bad {
    color: var(--danger, #e5484d);
  }
  .bad,
  .muted {
    margin: 10px 0 0;
  }
</style>
