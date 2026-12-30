<script lang="ts">
  import { onMount } from 'svelte'
  import { boundsFor, watchMenuAnchor } from './anchored-menu'
  import Icon from '../components/Icon.svelte'
  import BlendRate from './BlendRate.svelte'
  import BlendUpcoming from './BlendUpcoming.svelte'
  import TransitionSettings from '../pages/settings/TransitionSettings.svelte'
  import { pairNotes } from './blend/pair-notes.svelte'
  import { confirm } from '../lib/confirm.svelte'
  import { t } from '../lib/i18n.svelte'
  import { blendType } from './blend/settings'
  import { buttonLabel, KIND_TEXT } from './blend/view'
  import { player } from './player.svelte'
  import { pop, scale } from '../lib/motion'
  import { settings } from '../lib/settings.svelte'
  import { remoteFlags } from '../lib/remote-flags.svelte'
  import { isRoomContext } from '../lib/rooms/room-context'
  import { blendRatings } from './blend/ratings.svelte'
  import { party } from './blend/party.svelte'
  import { toast } from '../lib/toast.svelte'
  import { deepReason, mySubscription } from '../lib/my-subscription.svelte'
  import { deepLocked } from '../lib/subscription'

  async function clearNotes() {
    const shelf = pairNotes.active
    if (!shelf || !await confirm.ask({
      title: t('Очистить уточнения переходов?'),
      text: t('Удалятся уточнения для всех пар этого аккаунта на этом ПК. Оценки видов останутся.'),
      yes: t('Очистить'), no: t('Отмена'), danger: true,
    })) return
    if (shelf.current() && !pairNotes.clear(shelf)) toast.show(t('Не удалось записать уточнение на этом ПК.'))
  }

  let open = $state(false)
  let root: HTMLDivElement | undefined = $state()
  let trigger = $state<HTMLButtonElement>()

  /** Сведение отключено дистанционно: само сведение недоступно, но обычный переход и кроссфейд можно выбрать. */
  const blendOff = $derived(remoteFlags.off('blend'))
  const offNote = $derived(t('Сведение временно отключено. Ваша настройка сохранится.'))
  $effect(() => {
    if (open && !blendOff) void pairNotes.open()
  })
  const on = $derived(player.blendOn)
  const type = $derived(blendType(settings.get('audio.blend_type')))
  const label = $derived(buttonLabel(on, type))

  let bounds = $state({ down: false, room: 0, width: 340, inset: -8, gap: 10 })
  function place() {
    if (root) bounds = boundsFor(root, 340)
  }
  $effect(() => {
    if (!open || !root) return
    return watchMenuAnchor(root, place)
  })

  function toggle() {
    if (!open) place()
    open = !open
  }

  function closeKey(e: KeyboardEvent) {
    // Первый Escape обрабатывает вложенный SonarSelect и возвращает фокус на строку.
    if (!open || e.key !== 'Escape' || e.defaultPrevented) return
    if (root?.querySelector('[data-select="blend-feedback"][aria-expanded="true"]')) return
    e.preventDefault()
    e.stopImmediatePropagation()
    open = false
    trigger?.focus({ preventScroll: true })
  }

  onMount(() => {
    const outside = (e: MouseEvent) => {
      if (open && root && !root.contains(e.target as Node)) open = false
    }
    window.addEventListener('mousedown', outside, true)
    return () => window.removeEventListener('mousedown', outside, true)
  })
</script>

<svelte:window onkeydowncapture={closeKey} />

<div class="wrap" bind:this={root}>
  <button
    bind:this={trigger}
    class="blend"
    class:active={on}
    class:open
    title={blendOff ? offNote : on ? t('Сведение: {kind}', { kind: t(KIND_TEXT[type].name) }) : t('Сведение')}
    aria-label={t('Сведение')}
    aria-haspopup="dialog" aria-expanded={open}
    onclick={toggle}
  >
    {#key label}
      <span class="face" class:badge={label !== ''}>
        {#if label}{t(label)}{:else}<Icon name="vinyl" size={17} />{/if}
      </span>
    {/key}
  </button>
  {#if !blendOff && blendRatings.ask && blendRatings.answer === null && !open}
    <i class="ask" aria-hidden="true" transition:scale={{ duration: 200, start: 0.4 }}></i>
  {/if}

  {#if open}
    <div class="pop" class:down={bounds.down} style:max-height="{bounds.room}px" style:width="{bounds.width}px" style:right="{bounds.inset}px" style:--menu-gap="{bounds.gap}px" data-local-menu="blend" role="dialog" aria-label={t('Сведение')} tabindex="0" in:pop={{ y: bounds.down ? -8 : 8 }} out:pop={{ y: bounds.down ? -8 : 8 }}>
      <TransitionSettings compact>
        {#snippet details()}
          {#if !blendOff}<BlendRate />{/if}
          {#if on && !isRoomContext(player.context)}<BlendUpcoming />{/if}
        {/snippet}
      </TransitionSettings>
      {#if !blendOff && !isRoomContext(player.context) && (party.active || (player.current && !player.sharedSessionProtected))}
        <button class="act press" disabled={!party.active && !party.eligible} onclick={() => party.active ? party.end() : party.start()}>
          <Icon name="waveform" size={16} />{t(party.active ? 'Закончить сет' : 'Свести в сет')}
        </button>
        {#if !party.active && !party.eligible}
          <small class="party-hint">{deepLocked(mySubscription()) ? deepReason() : player.shuffle
            ? t('Для сета выключи перемешивание.') : t('Запусти плейлист хотя бы с двумя доступными треками.')}</small>
        {/if}
      {/if}
      {#if !blendOff && pairNotes.count}
        <button class="act press" onclick={clearNotes}>{t('Очистить уточнения переходов')}</button>
      {/if}
    </div>
  {/if}
</div>

<style>
  .wrap {
    position: relative;
  }
  /* висит «Как прошлый переход?» — точка, пока не открыли */
  .ask {
    position: absolute;
    top: 2px;
    right: 2px;
    width: 7px;
    height: 7px;
    border-radius: 50%;
    background: var(--accent);
    box-shadow: 0 0 0 2px var(--surface-1);
    pointer-events: none;
  }
  .blend {
    display: grid;
    place-items: center;
    min-width: 32px;
    height: 32px;
    padding: 0 6px;
    border-radius: 10px;
    color: var(--text-2);
    transition:
      color var(--normal) var(--ease),
      background var(--normal) var(--ease),
      box-shadow var(--normal) var(--ease);
  }
  .blend:hover,
  .blend.open {
    color: var(--text);
  }
  .blend.active {
    color: var(--text);
    background: color-mix(in srgb, var(--text) 14%, transparent);
    box-shadow: inset 0 0 0 1px color-mix(in srgb, var(--text) 10%, transparent);
  }
  .face {
    display: inline-flex;
    animation: fade 180ms var(--ease);
  }
  .face.badge {
    font-size: calc(12px * var(--fs, 1));
    font-weight: 700;
  }
  @keyframes fade {
    from {
      opacity: 0;
      scale: 0.8;
    }
  }
  .pop {
    position: absolute;
    bottom: calc(100% + var(--menu-gap));
    z-index: 20;
    display: grid;
    grid-template-columns: minmax(0, 1fr);
    gap: var(--sp-2);
    padding: var(--sp-3);
    border-radius: var(--radius-xl);
    background: color-mix(in srgb, var(--surface-1) 92%, var(--tint));
    border: 1px solid var(--border-strong);
    box-shadow: 0 22px 50px -12px rgba(0, 0, 0, 0.7);
    transform-origin: bottom right;
    overflow-y: auto;
    overscroll-behavior: contain;
    scrollbar-width: none;
  }
  .pop::-webkit-scrollbar { display: none; }
  .pop.down {
    top: calc(100% + var(--menu-gap));
    bottom: auto;
    transform-origin: top right;
  }
  .act {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    gap: 6px;
    min-height: 32px;
    padding: 4px 8px;
    border-radius: var(--radius-s);
    background: var(--plate);
    font-size: calc(12px * var(--fs, 1));
    font-weight: 600;
    line-height: 1.2;
    color: var(--text);
    transition:
      background var(--fast) var(--ease),
      opacity var(--normal) var(--ease);
  }
  .party-hint { color: var(--text-2); font-size: calc(12px * var(--fs, 1)); }
  .act:disabled { opacity: .46; cursor: default; }
  .act:hover:not(:disabled) {
    background: var(--hover);
  }
  @media (prefers-reduced-motion: reduce) {
    .face {
      animation: none;
    }
  }
</style>
