<script lang="ts">
  // Первый запуск (docs/ONBOARDING.md, Э2): поток вместо голых ворот входа. Встаёт поверх всего окна, когда сервер
  // Sonar настроен, а локальный статус уже прочитан и человек не вошёл (шаг 1), или когда вошёл, но ни одного сервиса нет (шаг 2). Какой шаг и
  // показывать ли вообще — решает lib/onboarding.svelte.ts по правилам onboarding-core.ts. Офлайн-режим скрывает поток; ошибка /health не скрывает форму. Пока после входа едет первый синк (входы с других устройств), вместо шага 2 —
  // «Проверяю входы…». Кнопки окна остаются: окно можно свернуть или спрятать в трей. Шаг 3 (подсказки) — `Tips.svelte`.
  import { onMount, untrack } from 'svelte'
  import { fade } from 'svelte/transition'
  import { account } from '../../lib/account.svelte'
  import { offline } from '../../lib/offline.svelte'
  import { onboarding, PROGRESS_STEPS, STEP_INDEX } from '../../lib/onboarding.svelte'
  import { t } from '../../lib/i18n.svelte'
  import { xfade } from '../../lib/motion'
  import { player } from '../../player/player.svelte'
  import WindowControls from '../WindowControls.svelte'
  import AccountStep from './AccountStep.svelte'
  import ServiceStep from './ServiceStep.svelte'
  import Tips from './Tips.svelte'
  import FirstArtistsStep from './FirstArtistsStep.svelte'
  import { firstArtists } from '../../lib/first-artists.svelte'
  import { canStartArtists } from '../../lib/first-artists'

  // Выключили офлайн-режим — заново спросить сервер: может, пора показать вход.
  $effect(() => {
    if (!offline.on && account.checked) void account.ping()
  })

  // Заблокировали — выкинуло из плеера: музыка стоп, дальше только экран входа со сроком и причиной.
  $effect(() => {
    if (account.banned) player.pause()
  })

  // Вошли: узнать, сколько сервисов уже подключено (в том числе пришедших с сервера), и выбрать шаг.
  $effect(() => {
    if (account.signedIn && !offline.on && !onboarding.closed) untrack(() => void onboarding.refresh())
  })

  $effect(() => {
    const id = account.user?.id ?? null
    const online = !offline.on
    untrack(() => {
      firstArtists.selectAccount(id)
      if (id && online) void firstArtists.refresh()
    })
  })

  onMount(() => {
    const stop = onboarding.start()
    const refresh = () => { if (!document.hidden) void firstArtists.refresh() }
    window.addEventListener('focus', refresh)
    document.addEventListener('visibilitychange', refresh)
    return () => {
      stop()
      window.removeEventListener('focus', refresh)
      document.removeEventListener('visibilitychange', refresh)
    }
  })

  /** Экран уже был на виду (шаг 1): пока читается статус сервисов, пустое окно не мигает исчезновением. */
  let shown = $state(false)
  $effect(() => {
    const phase = onboarding.phase
    if (onboarding.screen) shown = true
    else if (phase !== 'loading') shown = false
  })

  const source = $derived(firstArtists.source)
  const generation = $derived(firstArtists.generation)
  const starter = $derived(!offline.on && !!account.user && !firstArtists.pendingSkip && !!source
    && canStartArtists(firstArtists.decision, firstArtists.connected)
    && (firstArtists.requested || (onboarding.screen === null && onboarding.phase !== 'loading')))
  const total = $derived(starter || firstArtists.decision?.status === 'pending' ? PROGRESS_STEPS + 1 : PROGRESS_STEPS)
  const open = $derived(starter || onboarding.screen !== null || (onboarding.phase === 'loading' && shown))
  const current = $derived(starter ? 2 : onboarding.screen ? STEP_INDEX[onboarding.screen] : STEP_INDEX.service)
</script>

{#if open}
  <div class="flow" transition:fade={{ duration: 240 }} data-tauri-drag-region>
    <div class="controls"><WindowControls /></div>
    <div class="dots" role="img" aria-label={t('Шаг {n} из {total}', { n: current + 1, total })}>
      {#each { length: total } as _, i (i)}
        <i class:now={i === current} class:past={i < current}></i>
      {/each}
    </div>
    <div class="stage">
      {#if starter && source && generation !== null}
        {#key `${firstArtists.accountId}:${source}:${generation}`}<FirstArtistsStep {source} {generation} />{/key}
      {:else if onboarding.screen === 'account'}
        <div class="slot" in:xfade={{ duration: 220, delay: 140 }} out:xfade={{ duration: 140 }}><AccountStep /></div>
      {:else if onboarding.screen === 'service'}
        <div class="slot" in:xfade={{ duration: 220, delay: 140 }} out:xfade={{ duration: 140 }}><ServiceStep /></div>
      {:else if onboarding.phase === 'loading'}
        <!-- ждём входы с других устройств (первый синк): задержка в 400 мс — быстрый ответ не мигает надписью -->
        <div class="slot check" role="status" in:xfade={{ duration: 200, delay: 400 }} out:xfade={{ duration: 120 }}>
          <p>{t('Проверяю входы…')}</p>
        </div>
      {/if}
    </div>
  </div>
{/if}

<!-- шаг 3: подсказки поверх настоящего интерфейса; сами ждут, пока поток шагов 1–2 и модальные окна закрыты -->
{#if !starter}<Tips />{/if}

<style>
  .flow {
    position: fixed;
    inset: 0;
    z-index: 900;
    background: var(--bg, #000);
  }
  .controls {
    position: absolute;
    top: var(--sp-2);
    right: var(--sp-2);
    z-index: 2;
  }
  .dots {
    position: absolute;
    top: 26px;
    left: 50%;
    z-index: 2;
    display: flex;
    gap: var(--sp-2);
    transform: translateX(-50%);
  }
  .dots i {
    --dot: 7px;
    width: var(--dot);
    height: var(--dot);
    border-radius: 50%;
    background: var(--text);
    opacity: 0.2;
    transition: opacity var(--normal) var(--ease);
  }
  .dots i.past {
    opacity: 0.5;
  }
  .dots i.now {
    opacity: 1;
  }
  .stage {
    position: absolute;
    inset: 0;
  }
  .slot {
    position: absolute;
    inset: 0;
  }
  .check {
    display: grid;
    place-items: center;
  }
  .check p {
    margin: 0;
    font-size: var(--fs-meta);
    color: var(--text-3);
  }
</style>
