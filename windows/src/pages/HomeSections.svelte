<script lang="ts">
  import { onMount, tick } from 'svelte'
  import IconButton from '../components/IconButton.svelte'
  import Switch from '../components/settings/Switch.svelte'
  import { homeLayout, shiftSection, type HomeSection } from '../lib/home-sections'
  import { settings } from '../lib/settings.svelte'
  import { t } from '../lib/i18n.svelte'
  import './playlist-actions.css'

  let { onclose }: { onclose: () => void } = $props()
  const uid = $props.id()
  let dialog: HTMLDialogElement
  const layout = $derived(homeLayout(settings.get('home.sections')))
  const titles = $derived({
    pins: t('Закреплённое'), friends: t('Сейчас слушают друзья'), mixes: t('Для тебя'),
    recap: t('Итоги'), releases: t('Свежие релизы'), similar: t('Похоже на'),
    recent: t('Недавнее'), charts: t('Чарты Sonar'),
  })

  function toggle(id: HomeSection, on: boolean) {
    const hidden = on ? layout.hidden.filter(key => key !== id) : [...layout.hidden, id]
    settings.set('home.sections', { ...layout, hidden })
  }

  async function move(id: HomeSection, step: -1 | 1) {
    settings.set('home.sections', shiftSection(layout, id, step))
    await tick()
    const row = dialog.querySelector<HTMLElement>('[data-id="' + id + '"]')
    const same = row?.querySelector<HTMLButtonElement>(step === -1 ? '.up button' : '.down button')
    const next = same && !same.disabled ? same : row?.querySelector<HTMLButtonElement>('[role=switch]')
    next?.focus({ preventScroll:true })
    row?.scrollIntoView({ block:'nearest' })
  }
  onMount(() => {
    const opener = document.activeElement
    const el = dialog
    el.showModal()
    return () => {
      el.close()
      if (opener instanceof HTMLElement && opener.isConnected) opener.focus({ preventScroll:true })
    }
  })
</script>

<dialog closedby="any" bind:this={dialog} aria-labelledby={uid} class="playlist-dialog home-sections"
  oncancel={e => { e.preventDefault(); onclose() }} onkeydown={e => e.stopPropagation()}>
  <header>
    <h2 id={uid}>{t('Разделы Главной')}</h2>
    <IconButton icon="x" label={t('Закрыть')} onclick={onclose} />
  </header>
  <ol>
    {#each layout.order as id, i (id)}
      <li data-id={id}>
        <Switch title={titles[id]} on={!layout.hidden.includes(id)} onchange={on => toggle(id, on)} />
        <span class="up"><IconButton icon="chevronDown" label={t('Выше · {name}', {name:titles[id]})} size={16} disabled={!i} onclick={() => move(id, -1)} /></span>
        <span class="down"><IconButton icon="chevronDown" label={t('Ниже · {name}', {name:titles[id]})} size={16} disabled={i === layout.order.length - 1} onclick={() => move(id, 1)} /></span>
      </li>
    {/each}
  </ol>
  <button class="reset press" onclick={() => settings.set('home.sections', homeLayout())}>{t('Вернуть по умолчанию')}</button>
</dialog>

<style>
  dialog.home-sections { width: min(540px, 100vw - 24px); padding: var(--sp-4) }
  header, li { display: flex; align-items: center; gap: var(--sp-2) }
  header { justify-content: space-between }
  h2 { font-size: var(--fs-sub); margin: 0 }
  ol { list-style: none; margin: var(--sp-2) 0; padding: 0; overflow: auto }
  li { display: grid; grid-template-columns: minmax(0, 1fr) auto auto }
  li :global(.row) { min-width: 0 }
  .up, .down { display: flex }
  .up { transform: rotate(180deg) }
  .reset { min-height: var(--ctl-m); font-weight: 600; color: var(--text-2) }
  .reset:hover { color: var(--text) }
</style>
