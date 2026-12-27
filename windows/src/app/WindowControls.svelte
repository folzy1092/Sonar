<script lang="ts">
  import { onMount } from 'svelte'
  import Icon from '../components/Icon.svelte'
  import { router } from './router.svelte'
  import { backLayer, hasLayer, layerDepth } from '../lib/focus-layer'
  import ReleasesBell from './ReleasesBell.svelte'
  import FreeTestChip from './FreeTestChip.svelte'
  import { offline } from '../lib/offline.svelte'
  import { t } from '../lib/i18n.svelte'
  import { settings } from '../lib/settings.svelte'
  import { windowButtonsLook } from '../lib/window-buttons'
  import {
    closeWindow,
    isWindowMaximized,
    minimizeWindow,
    onWindowResized,
    toggleMaximizeWindow,
  } from '../lib/tauri'

  interface Props {
    /** Новинки и индикатор тестового режима есть только в основном окне. */
    history?: boolean
    extras?: boolean
  }
  let { extras = true, history = false }: Props = $props()

  let maximized = $state(false)
  // Интерфейс → Вид → Кнопки окна: значки Windows или три кружка macOS
  const mac = $derived(windowButtonsLook(settings.get('appearance.window_buttons'), navigator.platform) === 'macos')

  onMount(() => {
    const sync = async () => (maximized = await isWindowMaximized())
    sync()
    return onWindowResized(sync)
  })
</script>

<div class="controls">
  {#if history}
    <button class="ctl press" data-route-history="back" disabled={!router.canGoBack && !$layerDepth}
      aria-label={t('Назад')} title={t('Назад')} onclick={() => { if (!backLayer()) router.back() }}>
      <Icon name="chevronLeft" size={18} />
    </button>
    <button class="ctl press" data-route-history="forward" disabled={!router.canGoForward || !!$layerDepth}
      aria-label={t('Вперёд')} title={t('Вперёд')} onclick={() => { if (!hasLayer()) router.forward() }}>
      <Icon name="chevronRight" size={18} />
    </button>
  {/if}
  {#if extras}
    <FreeTestChip />
    {#if settings.get('notify.releases') && !offline.on}<ReleasesBell />{/if}
  {/if}
  {#if mac}
    <div class="lights">
      <button class="light close" aria-label={t('Закрыть')} title={t('Закрыть')} onclick={closeWindow}>
        <svg viewBox="0 0 12 12" aria-hidden="true"><path d="M4 4l4 4M8 4l-4 4" /></svg>
      </button>
      <button class="light min" aria-label={t('Свернуть')} title={t('Свернуть')} onclick={minimizeWindow}>
        <svg viewBox="0 0 12 12" aria-hidden="true"><path d="M3.5 6h5" /></svg>
      </button>
      <button
        class="light max"
        aria-label={maximized ? t('Восстановить') : t('Развернуть')}
        title={maximized ? t('Восстановить') : t('Развернуть')}
        onclick={toggleMaximizeWindow}
      >
        <svg viewBox="0 0 12 12" aria-hidden="true">{#if maximized}<path d="M3 3h4v4ZM9 9H5V5Z" />{:else}<path d="M3 7V3h4ZM9 5v4H5Z" />{/if}</svg>
      </button>
    </div>
  {:else}
    <button class="ctl press" aria-label={t('Свернуть')} title={t('Свернуть')} onclick={minimizeWindow}>
      <Icon name="minus" size={19} stroke={1.8} />
    </button>
    <button
      class="ctl press"
      aria-label={maximized ? t('Восстановить') : t('Развернуть')}
      title={maximized ? t('Восстановить') : t('Развернуть')}
      onclick={toggleMaximizeWindow}
    >
      <Icon name={maximized ? 'copy' : 'square'} size={17} stroke={1.8} />
    </button>
    <button class="ctl close press" aria-label={t('Закрыть')} title={t('Закрыть')} onclick={closeWindow}>
      <Icon name="x" size={19} stroke={1.8} />
    </button>
  {/if}
</div>

<style>
  .controls {
    display: flex;
    align-items: center;
    gap: 2px;
  }
  /* 34×32, приглушённые, при наведении светлеет только значок, у «×» — красный */
  .ctl {
    display: grid;
    place-items: center;
    flex: none;
    width: 34px;
    height: 32px;
    border-radius: 8px;
    color: var(--text-2);
    transition:
      color var(--fast) var(--ease),
      transform var(--fast) var(--ease);
  }
  .ctl:hover:not(:disabled),
  .ctl:focus-visible {
    color: var(--text);
  }
  .ctl.close:hover {
    color: var(--danger);
  }
  /* Colored traffic lights; hover/focus reveals the glyphs as a group. */
  .lights {
    display: flex;
    gap: 2px;
    padding: 0 6px;
  }
  .light {
    display: grid;
    place-items: center;
    position: relative;
    width: 23px;
    height: 32px;
    border-radius: 999px;
  }
  .light::before {
    content: '';
    position: absolute;
    inset: 50% auto auto 50%;
    transform: translate(-50%, -50%);
    width: 12px;
    height: 12px;
    border: 1px solid oklch(0 0 0 / 0.13);
    border-radius: 50%;
    background: var(--light-color);
  }
  .light.close { --light-color: #ff5f57; }
  .light.min { --light-color: #febc2e; }
  .light.max { --light-color: #28c840; }
  .light:active::before { filter: brightness(0.82); }
  .light svg {
    position: relative;
    width: 10px;
    height: 10px;
    fill: none;
    stroke: oklch(0 0 0 / 0.72);
    stroke-width: 1.4;
    stroke-linecap: round;
    opacity: 0;
    transition: opacity var(--fast) var(--ease);
  }
  .lights:hover svg,
  .lights:focus-within svg { opacity: 1; }
  .ctl:disabled {
    opacity: 0.3;
    cursor: default;
  }
</style>
