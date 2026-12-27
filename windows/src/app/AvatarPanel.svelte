<script lang="ts">
  // Живёт недолго: данные тянем при открытии (не чаще раза в 30 с), без интервала. Закрывается Esc, кликом мимо (кнопка-якорь не «мимо»:
  // её клик сам переключает) и выбором любого пункта.
  import { untrack } from 'svelte'
  import { focusLayer } from '../lib/focus-layer'
  import { shownSonarFailure } from '../lib/sonar-route.svelte'
  import UserFace from '../components/UserFace.svelte'
  import { pop } from '../lib/motion'
  import { friends } from '../lib/friends.svelte'
  import { account } from '../lib/account.svelte'
  import { offline } from '../lib/offline.svelte'
  import { router } from './router.svelte'
  import { t } from '../lib/i18n.svelte'
  import { friendRows, PANEL_WIDTH, panelPosition, type PanelPlacement, type PanelPos } from './avatar-panel'

  /** Не чаще раза в это время тянем данные при открытии панели, мс. */
  const LOAD_EVERY_MS = 30_000
  /** Транзиции: откуда выезжает панель (px по вертикали) и откуда растёт. */
  const MOTION: Record<PanelPlacement, { y: number; origin: string }> = {
    below: { y: -6, origin: 'top right' },
    above: { y: 6, origin: 'bottom right' },
    right: { y: 0, origin: 'center left' },
    left: { y: 0, origin: 'center right' },
  }

  /** Переносит узел в body: иначе панель оказывается внутри stacking context родителя (например .island) и уходит под плеер. */
  function portal(node: HTMLElement) {
    document.body.appendChild(node)
    return { destroy: () => node.remove() }
  }

  let {
    open,
    anchor,
    placement,
    onclose,
  }: { open: boolean; anchor: HTMLElement | undefined; placement: PanelPlacement; onclose: () => void } = $props()

  let panel: HTMLElement | undefined = $state()
  let pos = $state<PanelPos | null>(null)

  const usable = $derived(account.signedIn && !offline.on && !(account.checked && !account.reachable))
  const people = $derived(usable ? friendRows(friends.now, friends.list, Infinity) : [])
  let viewport = $state(window.innerWidth)
  const columns = $derived(Math.max(1, Math.min(Math.floor(viewport / 720), Math.ceil(people.length / 6))))
  const width = $derived(Math.min(PANEL_WIDTH * columns, viewport * 0.72))
  const notice = $derived(
    !account.signedIn ? t('Нужен вход') : offline.on ? t('Офлайн-режим') : account.checked && !account.reachable ? account.connectionIssue : '',
  )

  let lastLoad = 0
  let lastScope = -1
  let pendingScope = $state<number | null>(null)
  const pending = $derived(pendingScope === account.sessionGeneration)

  async function refresh() {
    const scope = account.sessionGeneration
    if (pendingScope === scope || !usable) return
    pendingScope = scope
    try { await friends.refresh() } finally { if (pendingScope === scope) pendingScope = null }
  }

  function place() {
    if (!anchor) return
    pos = panelPosition(anchor.getBoundingClientRect(), placement, { width: window.innerWidth, height: window.innerHeight }, width)
  }

  $effect(() => {
    if (!open) return
    place()
  })
  $effect(() => {
    const scope = account.sessionGeneration
    if (!open || !usable) return
    untrack(() => {
      const at = Date.now()
      if (lastScope === scope && at - lastLoad < LOAD_EVERY_MS) return
      lastScope = scope
      lastLoad = at
      void friends.loadNow()
      if (friends.list === null) void refresh()
    })
  })

  $effect(() => {
    if (open && panel && anchor) return focusLayer(panel, {
      kind:'popover', anchor, first:':scope',
      back:() => { onclose(); anchor?.focus({preventScroll:true}) }
    }).destroy
  })

  function pick(action: () => void) {
    action()
    onclose()
  }

</script>

<svelte:window bind:innerWidth={viewport} onresize={() => open && place()} />

{#if open && pos}
  <div
    class="panel"
    use:portal
    tabindex="-1"
    role="dialog"
    aria-label={t('Друзья')}
    bind:this={panel}
    onoutrostart={e => { e.currentTarget.inert = true }}
    onintrostart={e => { e.currentTarget.inert = false }}
    style:left="{pos.left}px"
    style:top={pos.top === null ? null : `${pos.top}px`}
    style:bottom={pos.bottom === null ? null : `${pos.bottom}px`}
    style:max-height="min(60vh, {pos.maxHeight}px)"
    style:width="{width}px"
    style:transform-origin={MOTION[placement].origin}
    in:pop={{ y: MOTION[placement].y }}
    out:pop={{ y: MOTION[placement].y }}
  >
    <div class="body app-scroll">
      {#if !usable}
        <p class="notice">{notice}</p>
      {:else}
        {#if pending}
          <p class="notice" role="status">{t('Загружаю…')}</p>
        {:else if friends.trouble === 'error'}
          <p class="notice" role="status">{t(shownSonarFailure(friends.listIssue))}</p>
          <button type="button" class="row" onclick={refresh}>{t('Повторить')}</button>
        {/if}
        {#if people.length}
          <section style:--columns={columns}>
            <h3>{t('Друзья')}</h3>
            {#each people as f (f.user.username)}
              <button class="row" onclick={() => pick(() => router.go('user', f.user.username))}>
                <UserFace url={f.user.avatar_url} name={f.user.display_name} size={36} />
                <span class="meta">
                  <b>{f.user.display_name}</b>
                  {#if f.track}<small>{f.track.title} · {f.track.artist}</small>{/if}
                </span>
                {#if f.online}<span class="online" role="img" title={t('В сети')} aria-label={t('В сети')}></span>{/if}
              </button>
            {/each}
          </section>
        {:else if !pending && friends.trouble !== 'error'}
          <p class="notice">{friends.list === null ? t('Загружаю…') : t('Друзья') + ' · 0'}</p>
        {/if}
      {/if}
    </div>
  </div>
{/if}

<style>
  .panel {
    position: fixed;
    z-index: 58; /* выше всплывашки обновления (55), ниже тостов (60); панель живёт в body (portal) */
    display: flex;
    flex-direction: column;
    padding: 6px;
    border-radius: 16px;
    outline: none;
    background: var(--surface-2);
    border: 1px solid var(--border-strong);
    box-shadow: 0 18px 44px rgba(0, 0, 0, 0.5);
  }
  .body {
    flex: 1;
    min-height: 0;
    overflow-y: auto;
    padding: 2px 0 4px;
  }
  section { display:grid; grid-template-columns:repeat(var(--columns), minmax(0,1fr)) }
  h3 {
    grid-column:1/-1;
    display: flex;
    align-items: baseline;
    justify-content: space-between;
    margin: 6px var(--sp-2) var(--sp-1);
    color: var(--text-3);
    font-size: calc(11px * var(--fs, 1));
    font-weight: 600;
  }
  .row {
    display: flex;
    align-items: center;
    gap: 10px;
    width: 100%;
    padding: 6px var(--sp-2);
    border-radius: 10px;
    text-align: left;
    transition: background var(--fast) var(--ease);
  }
  button.row:hover {
    background: var(--hover);
  }
  .meta {
    flex: 1;
    min-width: 0;
    display: flex;
    flex-direction: column;
  }
  .meta b,
  .meta small {
    overflow: hidden;
    white-space: nowrap;
    text-overflow: ellipsis;
  }
  .meta b {
    font-size: calc(13px * var(--fs, 1));
  }
  .meta small {
    color: var(--text-3);
    font-size: calc(12px * var(--fs, 1));
  }
  .online {
    flex: none;
    width: 8px;
    height: 8px;
    border-radius: 50%;
    background: var(--online);
  }
  .notice {
    margin: 10px var(--sp-2) var(--sp-3);
    color: var(--text-3);
    font-size: calc(13px * var(--fs, 1));
    line-height: 1.5;
  }
</style>
