<script lang="ts" generics="T extends string">
  // Строка выбора внутри панели (меню сведения, «Вид и текст» — docs/WINDOWS_CLIP_LYRICS_UI.md P1): название
  // слева, значение и шеврон справа; по клику список раскрывается в самой панели, под строкой, а не поверх —
  // ничего не обрезается, а раскрытый список прокручивается в зону видимости (низкое окно). Полные названия, галочка у выбранного. Клавиатура —
  // sonar-select.ts: стрелки, Home/End, Enter/пробел, Escape с возвратом фокуса на строку, Tab уводит дальше.
  import { onMount, tick, untrack } from 'svelte'
  import Icon from './Icon.svelte'
  import type { IconName } from './icons'
  import { reducedMotion, slide } from '../lib/motion'
  import { selectKey, startIndex } from './sonar-select'

  interface Option {
    id: T
    label: string
    /** Пояснение под названием пункта. */
    hint?: string
    disabled?: boolean
  }
  interface Props {
    label: string
    value: T
    options: Option[]
    onchange: (v: T) => void
    /** Открыт ли список; `bind:open` — чтобы панель держала открытым только один. */
    open?: boolean
    /** Что показать справа вместо названия выбранного (короче или с числом). */
    display?: string
    icon?: IconName
    /** Метка строки для панели (`data-select`): вернуть на неё фокус. */
    name?: string
    disabled?: boolean
  }
  let { label, value, options, onchange, open = $bindable(false), display, icon, name, disabled = false }: Props = $props()

  const uid = $props.id()
  let root: HTMLDivElement | undefined = $state()
  let trigger: HTMLButtonElement | undefined = $state()
  let listEl: HTMLDivElement | undefined = $state()
  let active = $state(-1)

  const selected = $derived(options.findIndex((o) => o.id === value))
  const off = $derived(options.map((o) => !!o.disabled))
  const shown = $derived(display ?? options[selected]?.label ?? '')

  // открылся (кликом, стрелкой или снаружи через bind:open) — фокус на выбранный пункт, список в зоне видимости
  $effect(() => {
    if (!open) {
      untrack(() => (active = -1))
      return
    }
    untrack(() => {
      if (active < 0) active = startIndex(off, selected)
      void tick().then(() => {
        if (!open || !listEl) return
        listEl.querySelector<HTMLElement>(`[data-i="${active}"]`)?.focus({ preventScroll: true })
      })
    })
  })

  function close(focus: boolean) {
    open = false
    if (focus) trigger?.focus()
  }

  function choose(i: number) {
    const o = options[i]
    if (!o || o.disabled) return
    if (o.id !== value) onchange(o.id)
    close(true)
  }

  function focusOption(i: number) {
    active = i
    listEl?.querySelector<HTMLElement>(`[data-i="${i}"]`)?.focus()
  }

  function onKey(e: KeyboardEvent) {
    if (disabled) return
    const act = selectKey(e.key, { open, active, selected, disabled: off })
    if (!act) return
    if (act.type !== 'close' || act.focus) e.preventDefault()
    e.stopPropagation()
    if (act.type === 'open') {
      active = act.active
      open = true
    } else if (act.type === 'move') focusOption(act.active)
    else if (act.type === 'choose') choose(act.index)
    else close(act.focus)
  }

  onMount(() => {
    const outside = (e: MouseEvent) => {
      if (open && root && !root.contains(e.target as Node)) open = false
    }
    window.addEventListener('mousedown', outside, true)
    return () => window.removeEventListener('mousedown', outside, true)
  })
</script>

<div
  class="sel"
  class:open
  bind:this={root}
  onfocusout={(e) => {
    const to = e.relatedTarget as Node | null
    if (open && to && root && !root.contains(to)) open = false
  }}
>
  <button
    bind:this={trigger}
    type="button"
    class="row"
    id="{uid}-btn"
    data-select={name}
    aria-haspopup="listbox"
    aria-expanded={open}
    aria-controls={open ? `${uid}-list` : undefined}
    {disabled}
    onclick={() => (open = !open)}
    onkeydown={onKey}
  >
    {#if icon}<span class="ic"><Icon name={icon} size={16} /></span>{/if}
    <span class="name">{label}</span>
    <span class="val">{shown}</span>
    <span class="chev"><Icon name="chevronDown" size={14} /></span>
  </button>
  {#if open}
    <div
      class="list"
      id="{uid}-list"
      role="listbox"
      tabindex="-1"
      aria-label={label}
      bind:this={listEl}
      onkeydown={onKey}
      transition:slide={{ duration: 200 }}
      onintroend={() => listEl?.scrollIntoView({ block: 'nearest', behavior: reducedMotion() ? 'auto' : 'smooth' })}
    >
      {#each options as o, i (o.id)}
        <button
          type="button"
          class="opt"
          role="option"
          data-i={i}
          aria-selected={i === selected}
          aria-disabled={o.disabled || undefined}
          disabled={o.disabled}
          tabindex={i === active ? 0 : -1}
          onfocus={() => (active = i)}
          onclick={() => choose(i)}
        >
          <span class="txt">
            <span>{o.label}</span>
            {#if o.hint}<small>{o.hint}</small>{/if}
          </span>
          <span class="tick">{#if i === selected}<Icon name="check" size={16} />{/if}</span>
        </button>
      {/each}
    </div>
  {/if}
</div>

<style>
  .sel {
    display: grid;
    min-width: 0;
  }
  .row {
    display: grid;
    /* название не сжимается уже самого длинного слова, уступает и переносится значение */
    grid-template-columns: auto minmax(auto, 1fr) minmax(0, auto) auto;
    align-items: center;
    column-gap: var(--sp-2);
    width: 100%;
    min-height: 36px;
    padding: 6px 8px 6px var(--sel-pad, 10px);
    border-radius: var(--radius-s);
    text-align: left;
    color: var(--text);
    transition: background var(--fast) var(--ease);
  }
  .row:hover:not(:disabled) {
    background: var(--hover);
  }
  .row:disabled {
    opacity: 0.5;
    cursor: default;
  }
  .ic {
    display: grid;
    color: var(--text-2);
  }
  .row:not(:has(.ic)) {
    grid-template-columns: minmax(auto, 1fr) minmax(0, auto) auto;
  }
  .name {
    font-size: var(--sel-fs, calc(13px * var(--fs, 1)));
    font-weight: 600;
    line-height: 1.3;
    overflow-wrap: break-word;
  }
  /* значение не режется многоточием: длинное переносится и остаётся прижатым вправо */
  .val {
    max-width: 22ch;
    font-size: calc(13px * var(--fs, 1));
    line-height: 1.3;
    color: var(--text-2);
    text-align: right;
    overflow-wrap: anywhere;
    font-variant-numeric: tabular-nums;
  }
  .chev {
    display: grid;
    color: var(--text-3);
    transition: rotate var(--normal) var(--ease);
  }
  .open .chev {
    rotate: 180deg;
  }
  .list {
    display: grid;
    gap: 2px;
    margin: 4px var(--sel-list-inset, 0px) 2px;
    padding: 4px;
    border-radius: var(--radius-m);
    background: var(--plate);
    outline: none;
  }
  .opt {
    display: grid;
    grid-template-columns: minmax(0, 1fr) 16px;
    align-items: center;
    gap: var(--sp-2);
    min-height: 34px;
    padding: 6px 8px 6px 10px;
    border-radius: var(--radius-s);
    text-align: left;
    color: var(--text-2);
    transition:
      background var(--fast) var(--ease),
      color var(--fast) var(--ease);
  }
  .opt:hover:not(:disabled) {
    background: var(--hover);
    color: var(--text);
  }
  .opt[aria-selected='true'] {
    color: var(--text);
    font-weight: 600;
  }
  .opt:disabled {
    opacity: 0.45;
    cursor: default;
  }
  .txt {
    display: grid;
    gap: 2px;
    min-width: 0;
    font-size: calc(13px * var(--fs, 1));
    line-height: 1.3;
    overflow-wrap: anywhere;
  }
  .txt small {
    font-size: calc(12px * var(--fs, 1));
    font-weight: 400;
    color: var(--text-3);
  }
  .tick {
    display: grid;
    color: var(--text);
  }
</style>
