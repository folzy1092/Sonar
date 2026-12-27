<script lang="ts">
  import Icon from '../components/Icon.svelte'
  import { router } from './router.svelte'
  import { search } from './search.svelte'
  import Cover from '../components/Cover.svelte'
  import { onMount } from 'svelte'
  import { searchHistory, type SearchEntry } from '../lib/search-history.svelte'
  import { openRef } from './router.svelte'
  import { playStation } from '../player/autoplay.svelte'
  import { api, type Track } from '../lib/api'
  import { t } from '../lib/i18n.svelte'
  import { tick, untrack } from 'svelte'
  import { onImportScopeChange } from '../lib/import-scope'
  import { settings } from '../lib/settings.svelte'
  import { comboLabel } from '../lib/hotkeys-core'
  import { settingsPanel } from '../pages/settings-section.svelte'

  let { compact = false }: { compact?: boolean } = $props()
  import { fade } from 'svelte/transition'
  import { autocompleteSource } from './autocomplete-source.svelte'
  import { canSuggest, decideKey, suggest, type FieldState } from '../lib/autocomplete'
  import { reducedMotion, fly } from '../lib/motion'
  import { captureLibraryScope } from '../lib/library-scope'
  import { offline } from '../lib/offline.svelte'

  // недавнее под пустым полем: открывается кликом по полю, закрывается кликом мимо (или выбором)
  let open = $state(false)
  let root: HTMLDivElement | undefined = $state()
  const showRecent = $derived(!offline.on && open && !search.query.trim() && searchHistory.items.length > 0)
  let composing = $state(false)
  let selected = $state(0)
  const keys = $derived(compact ? comboLabel(settings.get('hotkeys.quick') || '') : [])
  const terms = $derived.by(() => {
    const term = search.query.trim()
    if (!open || composing || (!compact && !showRecent)) return []
    const prefix = term.toLowerCase()
    const matches = term && !offline.on ? autocompleteSource.candidates.filter(q => q.length > term.length && q.toLowerCase().startsWith(prefix)).slice(0, 6) : []
    // A repeat of the current text is useful only as the neutral selection
    // above actual options. Do not cover platform chips with a one-row echo.
    if (!matches.length && !showRecent && router.page === 'search') return []
    return [term, ...new Set(matches)]
  })
  const historyRows = $derived(showRecent ? searchHistory.items.slice(0, 8) : [])
  const count = $derived(terms.length + historyRows.length)
  const chosen = $derived(selected < count ? selected : 0)
  const suggestions = $derived(open && !composing && count > 0)
  const listId = $derived(compact ? 'title-results' : 'music-results')
  // Preserve native composition without sending partial syllables to providers.
  let composingText = $state('')

  // Серая подсказка-дописывание (lib/autocomplete.ts): слой под полем, Tab / → — принять.
  let input: HTMLInputElement | undefined = $state()
  let focused = $state(false)
  let caret = $state({ start: 0, end: 0 })
  /** Сдвиг прокрутки поля — слой подсказки едет вместе с текстом. */
  let scrollX = $state(0)
  /** Esc убрал подсказку к этому тексту; набрал дальше — подсказка вернётся. */
  let dismissedFor = $state<string | null>(null)

  autocompleteSource.watchLikes()

  const fieldState = $derived<FieldState>({ value: search.query, selectionStart: caret.start, selectionEnd: caret.end, composing })
  const hint = $derived(!offline.on && focused && dismissedFor !== search.query && canSuggest(fieldState) ? suggest(autocompleteSource.candidates, search.query) : null)
  const fadeMs = $derived(reducedMotion() ? 0 : 120)

  function syncCaret() {
    if (!input) return
    caret = { start: input.selectionStart ?? 0, end: input.selectionEnd ?? 0 }
    scrollX = input.scrollLeft
  }

  async function accept(value: string) {
    search.edit(value)
    dismissedFor = null
    open = false
    if (router.page !== 'search') router.go('search')
    await tick()
    if (!input) return
    input.setSelectionRange(value.length, value.length)
    input.scrollLeft = input.scrollWidth
    syncCaret()
  }

  /** Второй Esc (подсказки уже нет): закрыть недавнее, потом очистить, потом уйти из поля. */
  function escape() {
    if (open) open = false
    else if (search.query) search.query = ''
    else input?.blur()
  }

  function submit(value: string) {
    search.artistQuery = null
    search.edit(value)
    search.submit()
    open = false
    selected = 0
    settingsPanel.close()
    if (router.page !== 'search') router.go('search')
  }

  function onKeydown(e: KeyboardEvent) {
    if (composing || e.isComposing || e.keyCode === 229) return
    if (e.altKey || e.ctrlKey || e.metaKey) return
    if (suggestions && !e.shiftKey && (e.key === 'ArrowDown' || e.key === 'ArrowUp') && count > 1) {
      selected = (chosen + (e.key === 'ArrowDown' ? 1 : -1) + count) % count
      e.preventDefault()
      return
    }
    if (e.key === 'ArrowDown' && !e.shiftKey) {
      const first = document.querySelector<HTMLElement>('[data-search-key]')
      if (first) { e.preventDefault(); open = false; first.focus() }
      return
    }
    if (suggestions && chosen >= terms.length && historyRows[chosen - terms.length] && e.key === 'Enter' && !e.shiftKey) {
      e.preventDefault()
      // Only a deliberately selected history row plays; plain text submit never does.
      void pick(historyRows[chosen - terms.length])
      return
    }
    const d = decideKey(e.key, fieldState, hint, { shift: e.shiftKey })
    if (d.kind === 'accept') {
      e.preventDefault()
      void accept(d.value)
    } else if (d.kind === 'search') {
      e.preventDefault()
      submit(suggestions && terms[chosen] !== undefined ? terms[chosen] : d.value)
    } else if (e.key === 'Escape') {
      e.preventDefault()
      e.stopPropagation()
      if (open || d.kind === 'dismiss') {
        open = false
        dismissedFor = search.query
      } else escape()
    }
  }

  // Explicit search shortcut, or an ordinary page mount. The persistent title
  // field must not steal focus on Home, or from the restored search result.
  let focusSeen = untrack(() => search.focusRequest)
  $effect(() => {
    const req = search.focusRequest
    const node = input
    if (node && ((!compact && !untrack(() => search.restoreResult)) || req !== focusSeen)) node.focus({ preventScroll: true })
    focusSeen = req
  })

  $effect(() => onImportScopeChange(() => {
    composing = false
    composingText = ''
    selected = 0
    open = false
    input?.blur()
  }))
  $effect(() => searchHistory.syncSession())

  onMount(() => {
    const outside = (e: MouseEvent) => {
      if (open && root && !root.contains(e.target as Node)) open = false
    }
    // выделение мышью и перенос курсора — подсказка прячется, пока курсор не в конце
    const selection = () => document.activeElement === input && syncCaret()
    window.addEventListener('mousedown', outside, true)
    document.addEventListener('selectionchange', selection)
    return () => {
      pickRevision++
      window.removeEventListener('mousedown', outside, true)
      document.removeEventListener('selectionchange', selection)
    }
  })

  let pickRevision = 0
  async function pick(e: SearchEntry) {
    const my = ++pickRevision
    const current = captureLibraryScope()
    open = false
    if (e.kind === 'query') {
      submit(e.query)
      return
    }
    if (!e.ref) return
    if (e.kind === 'track') {
      if (router.page !== 'search') router.go('search')
      // трек из истории: сначала из кэша треков (полные данные), иначе — по сохранённому
      const stub = { ref: e.ref, title: e.title ?? '', artist: e.subtitle ?? '', artists: [], album: null, duration_ms: 0, cover_url: e.cover_url ?? null, url: null, explicit: false, available: true } as unknown as Track
      const [full] = await api.cachedTracks([e.ref]).catch(() => [] as Track[])
      if (my !== pickRevision || !current() || search.query || router.page !== 'search') return
      void playStation(full ?? stub)
    } else openRef(e.ref)
  }

  function edit(value: string) {
    pickRevision++
    selected = 0
    dismissedFor = null
    search.edit(value)
    syncCaret()
    if (compact) open = true
    if (!compact && value.trim() && router.page !== 'search') router.go('search')
  }

  function show() {
    focused = true
    selected = 0
    open = compact
    if (!offline.on) autocompleteSource.ensure()
    syncCaret()
  }
</script>

<div class="query" data-onboard-tip={compact ? 'search' : undefined} class:compact bind:this={root} onfocusout={(e) => {
  if (!root?.contains(e.relatedTarget as Node | null)) { open = false; selected = 0 }
}}>
  <label class="field">
    <Icon name="search" size={18} />
    <span class="inwrap">
      {#if hint}
        <span class="ghost" aria-hidden="true">
          <span class="ghost-line" style:transform="translateX({-scrollX}px)">
            <span class="typed">{search.query}</span>{#key hint.full}<span class="tail" in:fade|global={{ duration: fadeMs }}
                >{#if hint.relayout}<span class="arrow">&nbsp;→&nbsp;</span>{hint.full}{:else}{hint.tail}{/if}<span class="tab">Tab</span></span
              >{/key}
          </span>
        </span>
      {/if}
      <input
        bind:this={input}
        type="text"
        placeholder={t('Что включить?')}
        spellcheck="false"
        autocomplete="off"
        data-music-query
        aria-label={t('Поиск')}
        role="combobox"
        aria-autocomplete="both"
        aria-expanded={suggestions}
        aria-controls={listId}
        aria-activedescendant={suggestions ? listId + '-' + chosen : undefined}
        value={composing ? composingText : search.query}
        oninput={(e) => {
          if (composing || (e instanceof InputEvent && e.isComposing)) composingText = e.currentTarget.value
          else edit(e.currentTarget.value)
        }}
        onkeydown={onKeydown}
        onkeyup={syncCaret}
        onscroll={syncCaret}
        onfocus={show}
        onblur={() => (focused = false)}
        oncompositionstart={(e) => { composingText = e.currentTarget.value; composing = true }}
        oncompositionend={(e) => {
          if (!composing) return
          composing = false
          edit(e.currentTarget.value)
        }}
        onclick={() => {
          open = true
          if (!offline.on) void searchHistory.load()
        }}
      />
    </span>
    {#if keys.length && !focused}<span class="keys">{#each keys as key (key)}<kbd>{key}</kbd>{/each}</span>{/if}
  </label>
  <span class="sr" aria-live="polite">{hint ? t('Подсказка: {text}. Tab — дописать', { text: hint.full }) : ''}</span>
  {#if suggestions}
    <div class="recent" transition:fly={{ y: -6, duration: 200 }}>
      {#if showRecent}
        <div class="r-head">
          <b>{t('Недавнее')}</b>
          <button class="r-clear" onmousedown={e => e.preventDefault()} onclick={() => void searchHistory.clear()}>{t('Очистить')}</button>
        </div>
      {/if}
      <div role="listbox" id={listId} aria-label={t('Поиск')}>
      {#each terms as term, i}
        <button class="r-item" role="option" aria-selected={chosen === i} id={listId + '-' + i}
          tabindex="-1" onmousedown={e => e.preventDefault()} onclick={() => submit(term)}>
          <span class="r-ic"><Icon name="search" size={16}/></span><span class="r-title">{term || t('Поиск')}</span>
        </button>
      {/each}
      {#each historyRows as e, i (e.kind + (e.ref ?? e.query))}
        <button class="r-item" role="option" aria-selected={chosen === terms.length + i} id={listId + '-' + (terms.length + i)}
          aria-label={e.kind === 'track' ? t('Слушать') + ': ' + (e.title ?? e.query) : undefined}
          tabindex="-1" onmousedown={e => e.preventDefault()} onclick={() => pick(e)}>
          {#if e.kind === 'query'}
            <span class="r-ic"><Icon name="history" size={16} /></span>
            <span class="r-text"><span class="r-title">{e.query}</span></span>
          {:else}
            <span class="r-cover" class:round={e.kind === 'artist'}><Cover url={e.cover_url ?? null} size={32} radius={e.kind === 'artist' ? '50%' : '7px'} /></span>
            <span class="r-text">
              <span class="r-title">{e.title}</span>
              <span class="r-sub">{e.kind === 'track' ? t('Трек') : e.kind === 'artist' ? t('Исполнитель') : e.kind === 'album' ? t('Альбом') : t('Плейлист')}{#if e.subtitle}&nbsp;· {e.subtitle}{/if}</span>
            </span>
          {/if}
        </button>
      {/each}
      </div>
    </div>
  {/if}

</div>

<style>
  .query {
    position: relative;
    display: flex;
    align-items: center;
    gap: 8px;
    min-width: 0;
    flex: 1;
  }
  .compact { width: min(100%, calc(var(--card-w) * 2.4)); flex: 0 1 auto; }
  .compact .field { height:var(--ctl-s); padding-inline: var(--sp-3); }
  .keys { display:flex; gap:var(--sp-1); }
  kbd { font:inherit; font-size:var(--fs-meta); }
  @media(max-width:799px) { .keys {display:none;} }
  .recent {
    position: absolute;
    top: calc(100% + 8px);
    left: 0;
    z-index: 30;
    width: min(460px, max(100%, 190px));
    max-height: 55vh; overflow-y: auto;
    padding: 8px;
    border-radius: var(--radius-l);
    background: var(--surface-2);
    border: 1px solid var(--card-line);
    box-shadow:
      0 18px 40px oklch(0 0 0 / 0.45),
      var(--sheen);
  }
  .r-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    padding: 4px 8px 8px;
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-3);
  }
  .r-clear {
    color: var(--text-2);
    font-size: calc(12px * var(--fs, 1));
  }
  .r-clear:hover {
    color: var(--text);
  }
  .r-item {
    display: flex;
    align-items: center;
    gap: 10px;
    width: 100%;
    padding: 6px 8px;
    border-radius: var(--radius-m);
    text-align: left;
    transition: background var(--fast) var(--ease);
  }
  .r-item:hover, .r-item[aria-selected=true] {
    background: var(--hover);
  }
  .r-ic {
    display: grid;
    place-items: center;
    width: 32px;
    height: 32px;
    color: var(--text-3);
  }
  .r-text {
    display: flex;
    flex-direction: column;
    min-width: 0;
  }
  .r-title,
  .r-sub {
    overflow: hidden;
    white-space: nowrap;
    text-overflow: ellipsis;
  }
  .r-sub {
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-3);
  }
  .field {
    min-width: 0;
    flex: 1;
    display: flex;
    align-items: center;
    gap: 10px;
    height: 40px;
    padding: 0 14px;
    border-radius: 999px;
    background: var(--plate);
    border: 1px solid var(--border);
    color: var(--text-3);
    transition:
      border-color var(--fast) var(--ease),
      background var(--fast) var(--ease);
  }
  .field:focus-within {
    border-color: var(--border-strong);
    background: var(--surface-2);
    color: var(--text-2);
  }
  /* поле и слой подсказки — один шрифт, интервал и отступы: буквы совпадают пиксель в пиксель */
  .inwrap {
    position: relative;
    flex: 1;
    min-width: 0;
    display: flex;
    align-items: center;
  }
  input {
    position: relative;
    flex: 1;
    min-width: 0;
    padding: 0;
    background: none;
    border: 0;
    outline: none;
    font: inherit;
    letter-spacing: inherit;
    color: var(--text);
    user-select: text;
  }
  .ghost {
    position: absolute;
    inset: 0;
    display: flex;
    align-items: center;
    overflow: hidden;
    pointer-events: none;
    font: inherit;
    letter-spacing: inherit;
    white-space: pre;
  }
  .ghost-line {
    display: flex;
    align-items: center;
  }
  .typed {
    color: transparent;
  }
  .tail {
    display: inline-flex;
    align-items: center;
    color: var(--text-3);
  }
  .arrow {
    opacity: 0.7;
  }
  .tab {
    margin-left: 8px;
    padding: 1px 5px;
    border-radius: 5px;
    border: 1px solid var(--border);
    font-size: calc(10px * var(--fs, 1));
    font-weight: 600;
    line-height: 1.3;
    letter-spacing: 0.02em;
    color: var(--text-3);
    opacity: 0.7;
  }
  .sr {
    position: absolute;
    width: 1px;
    height: 1px;
    overflow: hidden;
    clip-path: inset(50%);
    white-space: nowrap;
  }
  input::placeholder {
    color: var(--text-3);
  }
</style>
