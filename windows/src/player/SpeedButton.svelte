<script lang="ts">
  import { tick } from 'svelte'
  import Icon from '../components/Icon.svelte'
  import Switch from '../components/settings/Switch.svelte'
  import { pop, slide } from '../lib/motion'
  import { indicator } from '../lib/indicator'
  import Ruler from '../components/Ruler.svelte'
  import { t } from '../lib/i18n.svelte'
  import { PITCH_MAX, PITCH_MIN, SPEED_MAX, SPEED_MIN, SPEED_PRESETS, badge, tempo } from './tempo.svelte'
  import { player } from './player.svelte'
  import RoomSpeed from './RoomSpeed.svelte'
  import { roomLive } from '../lib/rooms/room-live.svelte'
  import { roomContext } from '../lib/rooms/room-context'
  import { roomSpeed } from '../lib/rooms/room-core'
  import { formatRoomSpeed } from '../lib/rooms/room-speed'
  import { SPACE_PRESETS } from './space'
  import { mySubscription } from '../lib/my-subscription.svelte'
  import { DEEP_SPACE_FROM, deepLocked } from '../lib/subscription'

  // The badge reports the active deck. The ruler and preset remain the user's target, never the transient blend rate.
  let deckRate = $state<number | null>(null)
  $effect(() => {
    const media = player.speedDeck
    const update = () => {
      const rate = media?.playbackRate
      deckRate = rate != null && Number.isFinite(rate) && rate > 0 ? Math.round(rate * 100) / 100 : null
    }
    update()
    media?.addEventListener('ratechange', update)
    return () => media?.removeEventListener('ratechange', update)
  })
  const activeRoom = $derived(roomLive.room && player.context === roomContext(roomLive.room.id) ? roomLive.room : null)
  const sharedRate = $derived(activeRoom ? roomSpeed(activeRoom) : player.roomSpeedLabel)
  const shownRate = $derived(sharedRate ?? deckRate ?? Math.round(player.speedTarget * 100) / 100)
  const shownBadge = $derived(sharedRate != null ? formatRoomSpeed(sharedRate) : badge(shownRate, tempo.linked ? 0 : tempo.pitch, tempo.reverbOn ? tempo.reverb : 0, tempo.space))

  let open = $state(false)
  /** Оплата включена, а Sonar Deep нет: реверб и пространство с 3D закрыты (docs/DEEP.md). */
  const locked = $derived(deepLocked(mySubscription()))
  let root: HTMLDivElement | undefined = $state()
  let panel = $state<HTMLDivElement>()
  let trigger = $state<HTMLButtonElement>()
  let down = $state(false)
  let room = $state(600)
  let wide = $state(320)
  let edge = $state(-8)
  const spaceHelp = $props.id()

  function place() {
    if (!root) return
    const r = root.getBoundingClientRect()
    const area = window.visualViewport
    const x = area?.offsetLeft ?? 0
    const y = area?.offsetTop ?? 0
    const right = x + (area?.width ?? innerWidth)
    const bottom = y + (area?.height ?? innerHeight)
    wide = Math.max(0, Math.min(320, right - x - 16))
    const panelRight = Math.max(x + 8 + wide, Math.min(right - 8, r.right + 8))
    edge = r.right - panelRight
    const above = Math.max(0, r.top - y - 18)
    const below = Math.max(0, bottom - r.bottom - 18)
    down = below > above
    room = Math.max(above, below)
  }

  function toggle() {
    if (open) open = false
    else show()
  }

  export function show() {
    if (open) return
    place()
    open = true
    void tick().then(() => { if (open) panel?.focus({preventScroll:true}) })
  }

  function closeKey(e: KeyboardEvent) {
    if (!open || e.key !== 'Escape') return
    e.preventDefault(); e.stopImmediatePropagation()
    open = false
    trigger?.focus({preventScroll:true})
  }

  const fmtRate = (v: number) => `x${v.toFixed(2)}`
  const fmtPitch = (v: number) => `${v > 0 ? '+' : ''}${v.toFixed(1)}`

  $effect(() => {
    if (!open || !root) return
    const observer = new ResizeObserver(place)
    observer.observe(root)
    const area = window.visualViewport
    window.addEventListener('resize',place)
    window.addEventListener('scroll',place,true)
    area?.addEventListener('resize',place)
    area?.addEventListener('scroll',place)
    return () => {
      observer.disconnect()
      window.removeEventListener('resize',place)
      window.removeEventListener('scroll',place,true)
      area?.removeEventListener('resize',place)
      area?.removeEventListener('scroll',place)
    }
  })

  function outside(e: PointerEvent) {
    if (open && root && !root.contains(e.target as Node)) open = false
  }
</script>

<svelte:window onpointerdowncapture={outside} onkeydowncapture={closeKey} />

{#snippet drum(label: string, value: number, min: number, max: number, step: number, text: string, set: (v: number) => void, reset: number, major: number, visibleLabel = true)}
  <div class="sl">
    {#if visibleLabel}<span class="sl-label">{label}</span>{/if}
    <Ruler {label} valueText={text} {value} {min} {max} {step} {reset} {major} px={6} onchange={set} />
    <div class="sl-line">
      <button class="pm press" aria-label={t('{label}: меньше', { label })} onclick={() => set(value - step)}><Icon name="minus" size={15} /></button>
      <button class="val" aria-label={t('Сбросить: {label}', {label})} title={t('Сбросить: {label}', {label})} onclick={() => set(reset)}>
        {text}<span aria-hidden="true" class="reset-note">{t('Сбросить')}</span>
      </button>
      <button class="pm press" aria-label={t('{label}: больше', { label })} onclick={() => set(value + step)}><Icon name="plus" size={15} /></button>
    </div>
  </div>
{/snippet}

<div class="wrap" bind:this={root}>
  <button
    class="speed"
    bind:this={trigger}
    class:active={shownBadge !== ''}
    class:mine={sharedRate == null && tempo.perTrack}
    class:open
    title={sharedRate != null ? t('В комнате {speed}', { speed: shownBadge }) : tempo.perTrack && shownRate === tempo.rate
      ? t('Свой звук трека: {rate}', { rate: fmtRate(shownRate) })
      : shownBadge !== ''
        ? t('Скорость и тональность: {rate}', { rate: fmtRate(shownRate) })
        : t('Скорость и тональность')}
    aria-label={sharedRate != null ? t('В комнате {speed}', { speed: shownBadge }) : t('Скорость и тональность')}
    aria-haspopup="dialog" aria-expanded={open}
    onclick={toggle}
  >
    {#key shownBadge === ''}
      <span class="face" class:badge={shownBadge !== ''}>
        {#if shownBadge}{shownBadge}{:else}<Icon name="clock" size={17} />{/if}
      </span>
    {/key}
  </button>

  {#if open}
    <div class="pop" class:down bind:this={panel} style:max-height="{room}px" style:width="{wide}px" style:right="{edge}px"
      data-local-menu="speed" role="dialog" aria-label={t('Скорость и тональность')} tabindex="0" in:pop={{ y: 0 }} out:pop={{ y: 0 }}>
      {#if sharedRate != null}
        {#if activeRoom}
          <RoomSpeed room={activeRoom} viewer={roomLive.me} onop={(op) => roomLive.op(op)} />
        {/if}
        <p class="room-hint">{t('В комнате личная скорость и тон отключены.')}</p>
      {:else}
      <div class="presets" use:indicator={{ key: tempo.rate, kind: 'pill' }}>
        {#each SPEED_PRESETS as p (p)}
          <button class:on={tempo.rate === p} aria-pressed={tempo.rate === p} onclick={() => tempo.setRate(p)}>x{p === 1 ? '1.0' : p}</button>
        {/each}
      </div>

      {@render drum(t('Скорость'), tempo.rate, SPEED_MIN, SPEED_MAX, 0.01, `x${tempo.rate.toFixed(2)}`, (v) => tempo.setRate(v), 1, 10)}
      {@render drum(t('Питч'), tempo.semitones, PITCH_MIN, PITCH_MAX, 0.1, `${fmtPitch(tempo.semitones)} st`, (v) => tempo.setPitch(v), 0, 10)}

      <div class="switches">
        <Switch
          title={t('Только для этого трека')}
          hint={t('На всех твоих устройствах')}
          on={tempo.perTrack}
          disabled={!tempo.hasTrack}
          onchange={(v) => tempo.setPerTrack(v)}
        />
        <Switch title={t('Менять тон со скоростью')} on={tempo.linked} onchange={(v) => tempo.setLinked(v)} />
        <Switch title={t('Сохранять скорость и тон')} hint={t('Для следующих треков')} on={tempo.keep} onchange={(v) => tempo.setKeep(v)} />
      </div>
      {/if}
      <div class="switches">
        <Switch
          title={t('Реверберация')}
          marker="sparkles"
          hint={locked ? t('Только с Sonar Deep') : undefined}
          on={tempo.reverbOn && !locked}
          disabled={locked}
          onchange={(v) => tempo.setReverbOn(v)}
        />
      </div>

      {#if tempo.reverbOn && !locked}
        <div class="rev" transition:slide={{ duration: 260 }}>
          {@render drum(t('Реверберация'), Math.round(tempo.reverb * 100), 0, 100, 1, `${Math.round(tempo.reverb * 100)}%`, (v) => tempo.setReverb(v / 100), 35, 10, false)}
        </div>
      {/if}

      <div class="switches">
        <Switch
          title={t('Пространство')}
          marker="sparkles"
          hint={t('Лучше в наушниках')}
          on={tempo.space > 0}
          onchange={(v) => tempo.setSpaceOn(v, locked ? DEEP_SPACE_FROM - 1 : Infinity)}
        />
      </div>

      {#if tempo.space > 0}
        <div class="rev" transition:slide={{ duration: 260 }}>
          <div class="presets space" use:indicator={{ key: tempo.space, kind: 'pill' }} role="radiogroup" aria-label={t('Пространство')}>
            {#each SPACE_PRESETS as d (d)}
              <button
                class:on={tempo.space === d}
                role="radio"
                aria-checked={tempo.space === d}
                disabled={locked && d >= DEEP_SPACE_FROM}
                title={locked && d >= DEEP_SPACE_FROM ? t('Только с Sonar Deep') : ''}
                onclick={() => tempo.setSpace(d)}>{d}D</button>
            {/each}
          </div>
          <div class="space-help">
            <button type="button" class="pm" aria-label={t('Что значит D?')} aria-describedby={spaceHelp}>
              <Icon name="info" size={16} />
            </button>
            <span id={spaceHelp} role="tooltip">{t('Звук плавно кружит вокруг головы. Чем больше D, тем шире, глубже и живее движение. Лучше в наушниках')}</span>
          </div>
        </div>
      {/if}
    </div>
  {/if}
</div>

<style>
  .wrap {
    position: relative;
  }
  .speed {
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
  .speed:hover,
  .speed.open {
    color: var(--text);
  }
  /* что-то настроено — кнопка мягко подсвечена, как эквалайзер */
  .speed.active {
    color: var(--text);
    background: color-mix(in srgb, var(--text) 14%, transparent);
    box-shadow: inset 0 0 0 1px color-mix(in srgb, var(--text) 10%, transparent);
  }
  /* у трека свой звук — точка в углу, появляется пружиной */
  .speed {
    position: relative;
  }
  .speed.mine::after {
    content: '';
    position: absolute;
    top: 3px;
    right: 3px;
    width: 6px;
    height: 6px;
    border-radius: 50%;
    background: var(--accent);
    animation: dot-in 260ms var(--ease);
  }
  @keyframes dot-in {
    from {
      transform: scale(0);
      opacity: 0;
    }
  }
  .face {
    display: inline-flex;
    animation: fade 180ms var(--ease);
  }
  .face.badge {
    font-size: calc(12px * var(--fs, 1));
    font-weight: 700;
    font-variant-numeric: tabular-nums;
  }
  @keyframes fade {
    from {
      opacity: 0;
      scale: 0.8;
    }
  }
  .pop {
    position: absolute;
    right: -8px;
    bottom: calc(100% + 10px);
    z-index: 20;
    width: 320px;
    padding: 12px 14px 8px;
    border-radius: 20px;
    background: color-mix(in srgb, var(--surface-1) 92%, var(--tint));
    border: 1px solid var(--border-strong);
    box-shadow: 0 22px 50px -12px rgba(0, 0, 0, 0.7);
    transform-origin: bottom right;
    overflow-y: auto;
    scrollbar-width: none;
  }
  .pop::-webkit-scrollbar { display: none; }
  .pop.down {
    top: calc(100% + 10px);
    bottom: auto;
    transform-origin: top right;
  }
  .room-hint { color: var(--text-2); font-size: calc(12px * var(--fs, 1)); }
  .presets {
    display: grid;
    grid-template-columns: repeat(6, minmax(0, 1fr));
    gap: 4px;
  }
  .presets :global(.tab-ind.pill) {
    border-radius: 9px;
    background: var(--text);
  }
  .presets button {
    min-height: 34px;
    padding: 4px;
    border-radius: 9px;
    background: var(--plate);
    font-size: calc(13px * var(--fs, 1));
    font-weight: 600;
    font-variant-numeric: tabular-nums;
    line-height: 1.2;
    overflow-wrap: anywhere;
    color: var(--text-2);
    transition: color var(--normal) var(--ease), background var(--fast) var(--ease);
  }
  .presets button:hover:not(.on, :disabled) {
    color: var(--text);
    background: var(--hover);
  }
  .presets button.on {
    background: transparent;
    color: var(--on-text);
  }
  .sl {
    padding-top: 12px;
  }
  .sl-label {
    display: block;
    margin-bottom: 4px;
    font-size: calc(14px * var(--fs, 1));
    font-weight: 700;
  }
  .sl-line {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 8px;
    margin-top: 6px;
  }
  .val {
    position: relative;
    min-width: 76px;
    padding: 5px 12px;
    border-radius: 9px;
    background: var(--plate);
    text-align: center;
    font-size: calc(13px * var(--fs, 1));
    font-weight: 700;
    font-variant-numeric: tabular-nums;
    animation: fade 160ms var(--ease);
  }
  .reset-note {
    display: none; position: absolute; z-index: 1;
    top: 100%; left: 50%; translate: -50% 2px;
    background: var(--surface-0-solid); color: var(--text);
    border: 1px solid var(--border-strong); padding: 3px 6px; border-radius: var(--radius-s);
  }
  .val:focus-visible .reset-note { display: block; }
  .space-help { display: flex; align-items: flex-start; gap: 8px; margin-top: 6px; }
  .space-help .pm { flex: none; }
  .space-help [role='tooltip'] { font-size: calc(12px * var(--fs, 1)); color: var(--text-2); visibility: hidden; }
  .space-help:hover [role='tooltip'], .space-help:focus-within [role='tooltip'] { visibility: visible; }
  .pm {
    display: grid;
    place-items: center;
    width: 34px;
    height: 30px;
    border-radius: 9px;
    background: var(--plate);
    color: var(--text-2);
    transition:
      background var(--fast) var(--ease),
      color var(--fast) var(--ease);
  }
  .pm:hover {
    background: var(--hover);
    color: var(--text);
  }
  .switches {
    margin-top: 10px;
  }
  .presets.space {
    margin: 4px 0 8px;
  }
  @media (prefers-reduced-motion: reduce) {
    .face,
    .val {
      animation: none;
    }
  }
</style>
