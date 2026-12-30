<script lang="ts">
  // Шаг 1 первого запуска (docs/ONBOARDING.md): знак Sonar, поле точек, одна строка о том, что это, и два пути:
  // «Создать аккаунт» и «Войти». Форма — тот же SignIn, что в «Аккаунт → Вход». Заблокированному (`account.banned`)
  // приветствие не нужно: сразу срок, причина и вход. «Слушать офлайн без входа» остаётся, пока не заблокирован.
  import SignIn from '../../components/account/SignIn.svelte'
  import WelcomeField from '../../components/WelcomeField.svelte'
  import { account } from '../../lib/account.svelte'
  import { untilText } from '../../lib/account-ban'
  import { t, lang } from '../../lib/i18n.svelte'
  import { offline } from '../../lib/offline.svelte'
  import { onboarding } from '../../lib/onboarding.svelte'
  import { pop, xfade } from '../../lib/motion'

  type Form = 'login' | 'register'

  let form = $state<Form | null>(null)
  const shown = $derived<Form | null>(account.banned ? (form ?? 'login') : form)
  const until = $derived(account.banned ? untilText(account.banned, lang()) : null)
</script>

<div class="step">
  <WelcomeField />
  <div class="col">
    <img class="logo" src={offline.src('/logo-mark.svg')} alt="" draggable="false" in:pop|global={{ duration: 420, y: 0, scale: 0.9 }} />
    {#if account.banned}
      <div class="ban" role="alert">
        <h2>{t('Учётная запись заблокирована')}</h2>
        <p>{until ? t('Срок: до {date}', { date: until }) : t('Срок: навсегда')}</p>
        {#if account.banned.reason}<p>{t('Причина: {reason}', { reason: account.banned.reason })}</p>{/if}
        <small>{t('Если это ошибка — напиши в @SonarMusicApp.')}</small>
      </div>
    {:else}
      <h1>Sonar</h1>
    {/if}
    {#if !account.reachable}
      <p class="lead" role="status">{account.pinging || !account.checked ? t('Проверяю…') : account.connectionIssue}</p>
      <button class="text" disabled={!account.checked || account.pinging} onclick={() => account.ping(true)}>{t('Повторить')}</button>
    {/if}
    <div class="swap">
      {#if shown === null}
        <div class="welcome" in:xfade={{ duration: 200, delay: 120 }} out:xfade={{ duration: 120 }}>
          <p class="lead">{t('Один плеер для SoundCloud, Яндекс Музыки, Spotify и YouTube Music.')}</p>
          <button class="primary" onclick={() => (form = 'register')}>{t('Создать аккаунт')}</button>
          <button class="ghost" onclick={() => (form = 'login')}>{t('аккаунт::Войти')}</button>
        </div>
      {:else}
        <div class="form" in:xfade={{ duration: 200, delay: 120 }} out:xfade={{ duration: 120 }}>
          <SignIn initialMode={shown} register={(login, password) => onboarding.register(login, password)} />
          {#if !account.banned}
            <button class="text" onclick={() => (form = null)}>{t('Назад')}</button>
          {/if}
        </div>
      {/if}
    </div>
    {#if !account.banned}
      <button class="text" onclick={() => offline.set(true)}>{t('Слушать офлайн без входа')}</button>
    {/if}
  </div>
</div>

<style>
  .step {
    /* сверху — место под кнопки окна и полоску шагов */
    --step-top: calc(var(--sp-7) + var(--sp-5));
    position: absolute;
    inset: 0;
    display: grid;
    place-items: center;
    overflow: auto;
    padding: var(--step-top) var(--sp-6) var(--sp-6);
  }
  .col {
    position: relative;
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: var(--sp-3);
    width: min(380px, 100%);
    margin: auto;
  }
  .logo {
    --mark: 72px;
    width: var(--mark);
    height: var(--mark);
  }
  h1 {
    margin: 0;
    font-size: var(--fs-h2);
    letter-spacing: 0.02em;
  }
  .ban {
    align-self: stretch;
    padding: var(--sp-3) var(--sp-4);
    border-radius: var(--radius-l);
    background: color-mix(in srgb, var(--danger, #e5484d) 14%, var(--plate));
    border: 1px solid color-mix(in srgb, var(--danger, #e5484d) 40%, transparent);
    font-size: var(--fs-meta);
    line-height: 1.5;
  }
  .ban h2 {
    margin: 0 0 var(--sp-1);
    font-size: var(--fs-sub);
  }
  .ban p {
    margin: 0;
  }
  .ban small {
    display: block;
    margin-top: var(--sp-2);
    color: var(--text-3);
  }
  /* приветствие и форма — в одной ячейке, чтобы при смене не прыгала раскладка */
  .swap {
    display: grid;
    justify-items: center;
    width: 100%;
  }
  .swap > * {
    grid-area: 1 / 1;
  }
  .welcome,
  .form {
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: var(--sp-3);
    width: 100%;
  }
  .welcome {
    max-width: 280px;
  }
  .lead {
    margin: 0 0 var(--sp-2);
    text-align: center;
    font-size: var(--fs-meta);
    line-height: 1.5;
    color: var(--text-3);
  }
  .primary,
  .ghost {
    width: 100%;
    height: var(--ctl-m);
    border-radius: var(--radius-m);
    font-weight: 700;
    transition:
      opacity var(--fast) var(--ease),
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
  .text {
    font-size: var(--fs-meta);
    color: var(--text-3);
    transition: color var(--fast) var(--ease);
  }
  .text:hover {
    color: var(--text);
  }
</style>
