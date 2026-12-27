<script lang="ts" generics="T extends string">
  // Выпадающий список настройки (как «Формат статуса» у Discord): название и подсказка слева,
  // справа кнопка с выбранным. Стрелки переносят фокус, Enter подтверждает, Escape отменяет.
  // Пункты появляются каскадом, у выбранного — галочка. Узкое окно — кнопка
  // уходит под название во всю ширину (общая раскладка settings-row.css).
  import { onMount, tick } from 'svelte'
  import { optionKey } from './option-keys'
  import './settings-row.css'
  import Icon from '../Icon.svelte'
  import { pop } from '../../lib/motion'
  import { cascade } from '../../lib/cascade'
  import Flag from '../Flag.svelte'
  import { t } from '../../lib/i18n.svelte'

  interface Props {
    title: string
    hint?: string
    value: T
    /** `flag` — флаг языка слева, `soon` — пункт виден, но выбрать нельзя. */
    options: { id: T; label: string; flag?: string; soon?: boolean }[]
    onchange: (v: T) => void
  }
  let { title, hint, value, options, onchange }: Props = $props()
  let open = $state(false)
  let root: HTMLDivElement | undefined = $state()
  const id = $props.id()
  let trigger = $state<HTMLButtonElement>()
  let above = $state(false)
  let height = $state(280)
  const cur = $derived(options.find((o) => o.id === value) ?? (options.length === 1 ? options[0] : undefined))
  const current = $derived(cur?.label ?? '')

  const choices = () => [...(root?.querySelectorAll<HTMLButtonElement>('[role=option]:enabled') ?? [])]

  async function expand() {
    if (!trigger) return
    const rect = trigger.getBoundingClientRect()
    const panel = trigger.closest('.scroll')?.getBoundingClientRect()
    const top = rect.top - Math.max(0, panel?.top ?? 0)
    const bottom = Math.min(window.innerHeight, panel?.bottom ?? window.innerHeight) - rect.bottom
    above = top > bottom && bottom < 300
    height = Math.min(320, Math.max(96, Math.floor((above ? top : bottom) - 12)))
    open = true
    await tick()
    if (!open) return
    const items = choices()
    const selected = items.find(el => el.getAttribute('aria-selected') === 'true') ?? items[0]
    selected?.focus({ preventScroll: true })
    selected?.scrollIntoView({ block: 'nearest', inline: 'nearest' })
  }

  function close() {
    open = false
    trigger?.focus({ preventScroll: true })
  }

  function key(event: KeyboardEvent) {
    if (!open) {
      if (event.key !== 'ArrowDown' && event.key !== 'ArrowUp') return
      event.preventDefault()
      void expand()
    } else if (event.key === 'Escape') {
      event.preventDefault()
      event.stopPropagation()
      close()
    } else if (event.key === 'Tab') {
      close()
    } else {
      optionKey(event, choices())
    }
  }

  onMount(() => {
    const outside = (e: Event) => {
      if (open && root && !root.contains(e.target as Node)) open = false
    }
    window.addEventListener('mousedown', outside, true)
    window.addEventListener('focusin', outside, true)
    return () => {
      window.removeEventListener('mousedown', outside, true)
      window.removeEventListener('focusin', outside, true)
    }
  })
</script>

<div class="set-row row" class:open>
  <span class="set-text">
    <b>{title}</b>
    {#if hint}<small>{hint}</small>{/if}
  </span>
  <div class="wrap" bind:this={root}>
    {#if options.length <= 1}
      <span class="cur">{current}</span>
    {:else}
      <button class="btn" class:open bind:this={trigger} aria-label="{title} · {current}"
        aria-haspopup="listbox" aria-expanded={open} aria-controls={open ? id : undefined}
        onkeydown={key} onclick={() => open ? close() : expand()}>
        {#if cur?.flag}<Flag lang={cur.flag} size={18} />{/if}
        <span class="cur">{current}</span>
        <span class="chev"><Icon name="chevronDown" size={15} /></span>
      </button>
      {#if open}
        <div class="list" class:above {id} role="listbox" aria-label={title} style:max-height="{height}px"
          use:cascade in:pop={{ y: above ? 6 : -6 }}>
          {#each options as o (o.id)}
            <button
              class="opt"
              class:on={o.id === value}
              role="option"
              tabindex="-1"
              onkeydown={key}
              aria-selected={o.id === value}
              disabled={o.soon}
              title={o.soon ? t('{label}: скоро', { label: o.label }) : undefined}
              onclick={() => {
                onchange(o.id)
                close()
              }}
              >{#if o.flag}<Flag lang={o.flag} size={18} />{/if}<span>{o.label}</span>{#if o.soon}<i class="soon">{t('скоро')}</i>{:else if o.id === value}<span class="tick"><Icon name="check" size={15} /></span>{/if}</button
            >
          {/each}
        </div>
      {/if}
    {/if}
  </div>
</div>

<style>
  .row {
    position: relative;
  }
  /* открытый список — поверх следующих строк настроек */
  .row.open {
    z-index: 50;
  }
  .wrap {
    position: relative;
    flex: 1 0 auto;
    display: flex;
    max-width: 100%;
    min-width: 0;
  }
  .btn {
    flex: 1 1 auto;
    display: inline-flex;
    align-items: center;
    gap: 8px;
    min-width: 0;
    max-width: 100%;
    height: 34px;
    padding: 0 10px 0 12px;
    border-radius: 11px;
    background: var(--surface-2);
    border: 1px solid var(--border);
    font-size: calc(13px * var(--fs, 1));
    font-weight: 600;
    transition: background var(--fast) var(--ease);
  }
  .btn:hover,
  .btn.open {
    background: var(--surface-3);
  }
  .cur {
    overflow: hidden;
    white-space: nowrap;
    text-overflow: ellipsis;
  }
  .chev {
    display: grid;
    margin-left: auto;
    color: var(--text-3);
    transition: transform var(--normal) var(--ease);
  }
  .open .chev {
    transform: rotate(180deg);
  }
  .list {
    position: absolute;
    top: calc(100% + 6px);
    right: 0;
    z-index: 30;
    display: flex;
    flex-direction: column;
    min-width: 100%;
    width: max-content;
    max-width: max(100%, min(280px, 60vw));
    overflow-y: auto;
    overscroll-behavior: contain;
    padding: 5px;
    border-radius: 14px;
    background: var(--surface-2);
    border: 1px solid var(--border-strong);
    box-shadow: 0 18px 40px rgba(0, 0, 0, 0.5);
    transform-origin: top right;
  }
  .list.above {
    top: auto;
    bottom: calc(100% + 6px);
    transform-origin: bottom right;
  }
  .opt {
    flex: none;
    scroll-margin: 5px;
    overflow-wrap: anywhere;
    display: flex;
    align-items: center;
    gap: 10px;
    padding: 8px 10px;
    border-radius: 9px;
    text-align: left;
    font-size: calc(13px * var(--fs, 1));
    color: var(--text-2);
    transition:
      background var(--fast) var(--ease),
      color var(--fast) var(--ease);
  }
  .opt:hover {
    background: var(--hover);
    color: var(--text);
  }
  .opt:disabled {
    cursor: default;
    opacity: 0.55;
  }
  .opt:disabled:hover {
    background: none;
    color: var(--text-2);
  }
  .soon {
    margin-left: auto;
    font-style: normal;
    font-size: calc(11px * var(--fs, 1));
    color: var(--text-3);
  }
  .tick {
    display: grid;
    margin-left: auto;
    color: var(--accent, var(--text));
  }
  .opt.on {
    background: var(--surface-3);
    color: var(--text);
    font-weight: 600;
  }
</style>
