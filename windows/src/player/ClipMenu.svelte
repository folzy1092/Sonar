<script lang="ts">
  // Меню кнопки видео в режиме клипа (docs/WINDOWS_CLIP_LYRICS_UI.md): всё служебное, что раньше постоянным рядом
  // стояло под кадром, — другой клип, «Это не тот клип», ссылка, ручной выбор, открыть на YouTube, начало песни в ролике
  // для слов и выключение режима. Открывается кликом; пока открыто, кадр закрыт и видео на паузе (`covered`).
  // Escape и клик мимо закрывают, фокус возвращается на кнопку.
  import { onMount, tick } from 'svelte'
  import Icon from '../components/Icon.svelte'
  import ManualClipLink from '../components/ManualClipLink.svelte'
  import { clips } from '../lib/clips/session.svelte'
  import { watchUrl } from '../lib/clips/manual-url'
  import { formatIntro } from '../lib/clips/clip-time'
  import { api } from '../lib/api'
  import { offline } from '../lib/offline.svelte'
  import { pop } from '../lib/motion'
  import { clipMenuPos } from './clip-menu-pos'
  import { t } from '../lib/i18n.svelte'
  import { windowsClipText } from '../lib/clips/windows-copy'

  let { anchor, onclose }: { anchor: HTMLElement; onclose: (restoreFocus: boolean) => void } = $props()

  const ctl = clips.ctl
  const view = $derived(clips.view)
  const video = $derived(view.kind === 'video' || view.kind === 'failed' ? view.video : null)
  const ref = $derived('ref' in view ? view.ref : null)
  let manual = $state(false)
  let box = $state<HTMLDivElement>()
  /** Положение над кнопкой; кнопка уезжает при изменении окна, поэтому считается заново (`place`). */
  let at = $state(place())
  function place() {
    return clipMenuPos(anchor.getBoundingClientRect(), { width: innerWidth, height: innerHeight })
  }

  function run(fn: () => void) {
    fn()
    onclose(true)
  }
  function external() {
    const url = view.kind === 'failed' ? watchUrl(view.video.id) : undefined
    if (url && !clips.unavailable && !offline.on) void api.openUrl(url).catch(() => undefined)
    onclose(true)
  }

  function toggleManual() {
    manual = !manual
    if (manual) void tick().then(() => box?.querySelector<HTMLInputElement>('.manual input')?.focus())
  }

  function items() { return [...(box?.querySelectorAll<HTMLElement>('[role="menuitem"]:not(:disabled)') ?? [])] }
  function keydown(e: KeyboardEvent) {
    if (e.key === 'Escape') { e.preventDefault(); e.stopPropagation(); onclose(true); return }
    if (e.key !== 'ArrowDown' && e.key !== 'ArrowUp' && e.key !== 'Home' && e.key !== 'End') return
    if ((e.target as HTMLElement | null)?.closest('input')) return
    const all = items()
    if (!all.length) return
    e.preventDefault()
    const i = all.indexOf(document.activeElement as HTMLElement)
    const n = e.key === 'Home' ? 0 : e.key === 'End' ? all.length - 1 : (i + (e.key === 'ArrowDown' ? 1 : -1) + all.length) % all.length
    all[n].focus()
  }
  function outside(e: PointerEvent) {
    const target = e.target as Node
    if (box?.contains(target) || anchor.contains(target)) return
    onclose(false)
  }

  onMount(() => {
    void tick().then(() => items()[0]?.focus())
    const resize = () => { at = place() }
    window.addEventListener('pointerdown', outside, true)
    window.addEventListener('resize', resize)
    return () => {
      window.removeEventListener('pointerdown', outside, true)
      window.removeEventListener('resize', resize)
    }
  })
</script>

<!-- svelte-ignore a11y_no_noninteractive_element_interactions -->
<div class="clip-menu" role="menu" tabindex="-1" aria-label={t('Клип')} bind:this={box} onkeydown={keydown}
  style:bottom="{at.bottom}px" style:right="{at.right}px" transition:pop={{ y: 6 }}>
  {#if video}
    <p class="src">
      <Icon name="video" size={16} />
      <span><b>YouTube</b>{video.channel ? ` · ${video.channel}` : ''}
        {#if video.official}<small>{windowsClipText('Официальный клип')}</small>{/if}
      </span>
    </p>
  {/if}
  {#if view.kind === 'video'}
    <div class="calibration" role="group" aria-label={t('Начало песни в клипе')}>
      <div class="intro">
        <span class="label">{t('Песня в клипе с')}</span>
        <button type="button" role="menuitem" aria-label={t('Раньше на 0,5 с')} title={t('Раньше на 0,5 с')} onclick={() => clips.nudgeIntro(-1)}><Icon name="minus" size={16} /></button>
        <b class="val">{formatIntro(clips.introSec)}</b>
        <button type="button" role="menuitem" aria-label={t('Позже на 0,5 с')} title={t('Позже на 0,5 с')} onclick={() => clips.nudgeIntro(1)}><Icon name="plus" size={16} /></button>
      </div>
      <div class="hint-row">
        <small class="hint">{t('Если слова отстают или спешат: где в ролике начинается сама песня')}</small>
        {#if clips.introSec !== 0}
          <button type="button" role="menuitem" class="reset" onclick={() => clips.nudgeIntro(0)}>{t('Сбросить')}</button>
        {/if}
      </div>
    </div>
  {/if}
  <div class="rows" role="group" aria-label={t('Клип')}>
    {#if video}
      <button type="button" role="menuitem" onclick={() => run(() => ctl.chooseOther())}><Icon name="queue" size={18} />{t('Выбрать другой клип')}</button>
      <button type="button" role="menuitem" onclick={() => run(() => ctl.reject())}><Icon name="x" size={18} />{t('Это не тот клип')}</button>
    {/if}
    {#if ref}
      <button type="button" role="menuitem" aria-expanded={manual} onclick={toggleManual}><Icon name="link" size={18} />{windowsClipText('Прямая ссылка')}</button>
      {#if manual}
        <div class="manual">{#key ref}<ManualClipLink trackRef={ref} onplay={() => onclose(false)} />{/key}</div>
      {/if}
    {/if}
  </div>
  {#if view.kind === 'video' && document.fullscreenEnabled}
    <small class="hint fullscreen">{windowsClipText('Во весь экран — кнопкой в плеере YouTube')}</small>
  {/if}
  <div class="rows exit" role="group" aria-label={t('Вернуться к треку')}>
    <button type="button" role="menuitem" onclick={() => run(() => ctl.skip())}><Icon name="x" size={18} />{t('Вернуться к треку')}</button>
    <button type="button" role="menuitem" onclick={() => run(() => ctl.disable())}><Icon name="video" size={18} />{t('Выключить клипы')}</button>
    {#if view.kind === 'failed'}
      <button class="external" type="button" role="menuitem" disabled={offline.on} onclick={external}><Icon name="browser" size={18} />{t('Открыть на YouTube')}</button>
    {/if}
  </div>
</div>

<style>
  .clip-menu {
    position: fixed;
    z-index: 60;
    display: flex;
    flex-direction: column;
    gap: 6px;
    width: 300px;
    max-height: calc(100vh - 96px);
    overflow-y: auto;
    scrollbar-width: none;
    padding: var(--sp-2);
    border-radius: var(--radius-l);
    background: var(--surface-2);
    border: 1px solid var(--border-strong);
    box-shadow: 0 16px 40px rgba(0, 0, 0, 0.45);
    color: var(--text);
    transform-origin: bottom right;
  }
  .clip-menu::-webkit-scrollbar { display: none; }
  .src {
    display: flex;
    align-items: center;
    gap: var(--sp-2);
    margin: 0;
    padding: 6px 10px 8px;
    font-size: var(--fs-2);
    color: var(--text);
    min-width: 0;
  }
  .src span {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .src small {
    display: block;
    color: var(--text-2);
    white-space: normal;
    font-size: calc(12px * var(--fs, 1));
  }
  .src b {
    color: var(--text);
    font-weight: 650;
  }
  button[role='menuitem'] {
    display: flex;
    align-items: center;
    gap: 10px;
    min-height: 36px;
    padding: 0 10px;
    border-radius: var(--radius-s);
    text-align: left;
    color: var(--text);
    font: inherit;
  }
  button[role='menuitem']:hover:not(:disabled),
  button[role='menuitem']:focus-visible {
    background: var(--hover);
  }
  button[role='menuitem']:focus-visible {
    outline: 2px solid var(--accent);
    outline-offset: -2px;
  }
  button[role='menuitem']:active:not(:disabled) {
    background: var(--press);
  }
  button[role='menuitem']:disabled {
    opacity: 0.45;
    cursor: default;
  }
  .rows, .calibration {
    display: grid;
    gap: 2px;
    min-width: 0;
    padding: 3px;
    border: 1px solid var(--border);
    border-radius: var(--radius-m);
    background: var(--plate);
  }
  .rows.exit { background: transparent; }
  .external { text-decoration: underline; text-underline-offset: 3px; }
  .fullscreen { display: block; padding-block: 0; }
  .intro {
    display: flex;
    align-items: center;
    gap: 4px;
    padding: 2px 6px 0 8px;
  }
  .intro .label {
    flex: 1;
    min-width: 0;
    font-size: var(--fs-2);
    color: var(--text-2);
    overflow-wrap: anywhere;
  }
  .val {
    min-width: 44px;
    text-align: center;
    font-size: var(--fs-2);
    color: var(--text);
    font-variant-numeric: tabular-nums;
  }
  .intro button[role='menuitem'] {
    justify-content: center;
    min-width: 32px;
    min-height: 32px;
    padding: 0;
  }
  .hint-row {
    display: flex;
    align-items: flex-start;
    gap: var(--sp-2);
  }
  .hint-row .reset {
    flex: none;
    min-height: 28px;
    padding: 0 8px;
    font-size: var(--fs-meta);
    color: var(--text-2);
  }
  .hint {
    flex: 1;
    padding: 2px 10px 4px;
    font-size: var(--fs-meta);
    color: var(--text-3);
  }
  .manual {
    display: grid;
    gap: var(--sp-2);
    padding: var(--sp-2) 10px var(--sp-3);
    font-size: var(--fs-2);
  }
</style>
