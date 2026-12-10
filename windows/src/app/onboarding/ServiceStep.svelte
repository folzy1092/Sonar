<script lang="ts">
  // Шаг 2 первого запуска (docs/ONBOARDING.md): первый сервис. Карточки и вход — те же, что в «Настройки → Сервисы»
  // (ServiceCard, общий `lock`, событие `login:code`); сервисы без входа в реестре не показываются. Пока ни один
  // не подключён, «Дальше» нет. Подключили (или вход пришёл с сервера) — карточки сворачиваются в строку
  // «Подключено: …», рядом «Дальше» и «Подключить ещё». Старому аккаунту (не создан в этом потоке) — «Позже»: поток
  // закрывается до следующего запуска. «Слушать офлайн без входа» — у всех, как на шаге 1.
  import { onMount } from 'svelte'
  import { listen } from '@tauri-apps/api/event'
  import ServiceCard, { FREE_LOCK, type ServiceLock } from '../../pages/settings/ServiceCard.svelte'
  import { cascade } from '../../lib/cascade'
  import { t } from '../../lib/i18n.svelte'
  import { offline } from '../../lib/offline.svelte'
  import { onboarding } from '../../lib/onboarding.svelte'
  import { xfade } from '../../lib/motion'
  import { ACCOUNT_SERVICES, statusOf, type ServiceInfo } from '../../lib/services'
  import { isTauri } from '../../lib/tauri'
  import type { ServiceStatus } from '../../lib/api'

  let lock = $state<ServiceLock>(FREE_LOCK)
  /** Человек сам подключил сервис на этом шаге (иначе вход пришёл с сервера: «Уже подключено»). */
  let touched = $state(false)
  /** «Подключить ещё»: карточки снова на экране и больше не сворачиваются. */
  let more = $state(false)

  const names = $derived(onboarding.connected.map((s) => t(s.name)).join(', '))
  /** Карточки сворачиваются в «Подключено: …», только пока вход не идёт: иначе код входа и «Проверяю…» пропали бы посреди входа. */
  const summary = $derived(onboarding.canContinue && !more && lock.waiting === null && lock.busy === null)

  function update(info: ServiceInfo, next: ServiceStatus) {
    onboarding.update(info, next)
    if (next.connected) touched = true
  }

  onMount(() => {
    if (!isTauri) return
    const off = listen<{ service: string; code: string; url: string }>('login:code', (e) => {
      lock = { ...lock, code: { service: e.payload.service, code: e.payload.code, url: e.payload.url } }
    })
    return () => void off.then((f) => f())
  })
</script>

<div class="step">
  <div class="col">
    <header>
      <h1>{summary ? t('Можно идти дальше') : t('Подключи сервис')}</h1>
      <p>{t('Нужен хотя бы один. Остальные можно добавить позже в настройках.')}</p>
    </header>

    <div class="swap">
      {#if summary}
        <p class="done" in:xfade={{ duration: 200, delay: 120 }} out:xfade={{ duration: 120 }}>
          {touched ? t('Подключено: {names}', { names }) : t('Уже подключено: {names}', { names })}
        </p>
      {:else}
        <div class="cards" in:xfade={{ duration: 200, delay: 120 }} out:xfade={{ duration: 120 }} use:cascade={ACCOUNT_SERVICES.length}>
          {#each ACCOUNT_SERVICES as s (s.id)}
            <ServiceCard info={s} state={statusOf(onboarding.status, s)} onchange={(next) => update(s, next)} bind:lock />
          {/each}
        </div>
      {/if}
    </div>

    <footer>
      {#if onboarding.canContinue}
        <div class="actions" in:xfade={{ duration: 200 }}>
          <button class="primary" onclick={() => onboarding.next()}>{t('Дальше')}</button>
          {#if summary}
            <button class="ghost" onclick={() => (more = true)}>{t('Подключить ещё')}</button>
          {/if}
        </div>
      {:else}
        <p class="wait" in:xfade={{ duration: 200 }}>{t('Кнопка «Дальше» появится, когда подключишь первый сервис.')}</p>
      {/if}
      <div class="later">
        {#if !onboarding.isNewAccount}
          <button class="text" onclick={() => onboarding.postpone()}>{t('Позже')}</button>
        {/if}
        <button class="text" onclick={() => offline.set(true)}>{t('Слушать офлайн без входа')}</button>
      </div>
    </footer>
  </div>
</div>

<style>
  .step {
    /* сверху — место под кнопки окна и полоску шагов */
    --step-top: calc(var(--sp-7) + var(--sp-5));
    position: absolute;
    inset: 0;
    display: grid;
    overflow: auto;
    padding: var(--step-top) var(--sp-6) var(--sp-6);
  }
  .col {
    display: flex;
    flex-direction: column;
    gap: var(--sp-5);
    width: min(860px, 100%);
    margin: auto;
  }
  header {
    text-align: center;
  }
  h1 {
    margin: 0 0 var(--sp-2);
    font-size: var(--fs-h2);
  }
  header p {
    margin: 0;
    font-size: var(--fs-meta);
    line-height: 1.5;
    color: var(--text-3);
  }
  .swap {
    display: grid;
  }
  .swap > * {
    grid-area: 1 / 1;
  }
  .cards {
    display: grid;
    grid-template-columns: repeat(auto-fill, minmax(min(100%, 380px), 1fr));
    align-items: start;
    gap: var(--sp-3);
  }
  .done {
    align-self: center;
    justify-self: center;
    margin: 0;
    padding: var(--sp-3) var(--sp-5);
    border-radius: var(--radius-l);
    background: var(--plate);
    border: 1px solid var(--card-line);
    text-align: center;
  }
  footer {
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: var(--sp-3);
    min-height: var(--ctl-m);
  }
  .later {
    display: flex;
    gap: var(--sp-4);
  }
  .text {
    font-size: var(--fs-meta);
    color: var(--text-3);
    transition: color var(--fast) var(--ease);
  }
  .text:hover {
    color: var(--text);
  }
  .actions {
    display: flex;
    gap: var(--sp-2);
  }
  .wait {
    margin: 0;
    align-self: center;
    font-size: var(--fs-meta);
    color: var(--text-3);
  }
  .primary,
  .ghost {
    height: var(--ctl-m);
    padding: 0 var(--sp-5);
    border-radius: var(--radius-m);
    font-weight: 700;
    transition:
      background var(--fast) var(--ease),
      transform var(--fast) var(--ease);
  }
  .primary {
    background: var(--text);
    color: var(--bg, #000);
  }
  .ghost {
    background: var(--surface-3);
    color: var(--text-2);
    font-weight: 600;
  }
  .ghost:hover {
    background: var(--hover);
    color: var(--text);
  }
  .primary:active,
  .ghost:active {
    transform: scale(0.98);
  }
</style>
