<script lang="ts">
  import { onMount } from 'svelte'
  import Icon from '../components/Icon.svelte'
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
    extras?: boolean
  }
  let { extras = true }: Props = $props()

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
        <svg viewBox="0 0 12 12" aria-hidden="true"><path d="M4 8V4h4M8 4v4H4" /></svg>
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
  /* macOS: три серых кружка 12 px; цвет и знак проступают только у кнопки под курсором (решение владельца 2026-11-28) */
  .lights {
    display: flex;
    gap: 8px;
    padding: 0 8px 0 6px;
  }
  .light {
    display: grid;
    place-items: center;
    width: 12px;
    height: 12px;
    border-radius: 50%;
    background: color-mix(in srgb, var(--text) 22%, transparent);
    transition:
      transform var(--fast) var(--ease),
      filter var(--fast) var(--ease),
      background-color var(--fast) var(--ease);
  }
  .light.close:hover,
  .light.close:focus-visible {
    background: #ff5f57;
  }
  .light.min:hover,
  .light.min:focus-visible {
    background: #febc2e;
  }
  .light.max:hover,
  .light.max:focus-visible {
    background: #28c840;
  }
  .light:active {
    transform: scale(0.88);
    filter: brightness(0.85);
  }
  .light svg {
    width: 8px;
    height: 8px;
    fill: none;
    stroke: rgba(0, 0, 0, 0.55);
    stroke-width: 1.4;
    stroke-linecap: round;
    opacity: 0;
    transition: opacity var(--fast) var(--ease);
  }
  .light:hover svg,
  .light:focus-visible svg {
    opacity: 1;
  }
  .ctl:disabled {
    opacity: 0.3;
    cursor: default;
  }
</style>
