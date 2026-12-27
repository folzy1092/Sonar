<script lang="ts">
  // «Новинки» — колокольчик в чёлке (lib/new-releases.svelte.ts): число — сколько
  // свежих релизов любимых исполнителей ещё не открывали. Клик — всплывашка со списком за неделю,
  // клик по строке — альбом открывается, трек SoundCloud играет. Открывается и закрывается только кликом.
  import Icon from '../components/Icon.svelte'
  import Cover from '../components/Cover.svelte'
  import { pop } from '../lib/motion'
  import { cascade } from '../lib/cascade'
  import { newReleases } from '../lib/new-releases.svelte'
  import { releaseLabel } from '../pages/home-data.svelte'
  import { t } from '../lib/i18n.svelte'
  import { tracksText } from '../lib/format'

  let open = $state(false)
  let onlyNew = $state(false)
  let tracks = $state(false)
  const rows = $derived(newReleases.feed(onlyNew, tracks))
  let root: HTMLElement | undefined = $state()

  function toggle() {
    open = !open
    if (open && !newReleases.fresh.length) void newReleases.check()
  }

  function outside(e: PointerEvent) {
    if (open && root && !root.contains(e.target as Node)) open = false
  }
</script>

<svelte:window onpointerdown={outside} onkeydown={(e) => e.key === 'Escape' && (open = false)} />

<div class="wrap" bind:this={root}>
  <button class="ctl press" class:on={open} aria-label={t('Новинки')} title={t('Новинки исполнителей')} aria-expanded={open} onclick={toggle}>
    <Icon name="bell" size={20} stroke={1.8} />
    {#if newReleases.unread > 0}<span class="badge" in:pop>{newReleases.unread > 9 ? '9+' : newReleases.unread}</span>{/if}
  </button>
  {#if open}
    <div class="pop" role="dialog" aria-label={t('Новинки')} in:pop={{ y: -6 }} out:pop={{ y: -6 }}>
      <b>{t('Новинки')}</b>
      {#if newReleases.fresh.length}
        <div class="tools">
          <button type="button" aria-pressed={onlyNew} onclick={() => onlyNew = !onlyNew}>{t('Непросмотренные')}</button>
          <button type="button" aria-pressed={tracks} onclick={() => tracks = !tracks}>{t('Только треки')}</button>
          {#if rows.some(row => newReleases.isNew(row))}
            <button type="button" onclick={() => newReleases.markSeen(rows)}>{t('Отметить все просмотренными')}</button>
          {/if}
        </div>
      {/if}
      {#if !newReleases.fresh.length}
        <p class="empty">{t('За неделю у любимых исполнителей ничего нового. Подпишись на исполнителя или лайкни его треки: его релизы появятся здесь.')}</p>
      {:else if !rows.length}
        <p class="empty" role="status">{t('Нет совпадений с фильтрами')}</p>
      {:else}
        <div class="rows app-scroll popover-feed" use:cascade>
          {#each rows as r (r.key)}
            <div class="entry">
            <button class="row" title={r.kind === 'album' ? t('Открыть') : t('Слушать')} onclick={() => ((open = false), newReleases.open(r))}>
              <Cover url={r.cover_url} size={36} source={r.ref} />
              <span class="txt"><span class="t">{#if newReleases.isNew(r)}<i class="new" role="img" aria-label={t('Новое')}></i>{/if}{r.title}</span><span class="a">{r.artist}{#if r.count > 1}&nbsp;· {tracksText(r.count)}{/if} · {releaseLabel(r.released) ?? r.released}</span></span>
              <span class="action" aria-hidden="true"><Icon name={r.kind === 'album' ? 'disc' : 'play'} size={20} filled={r.kind !== 'album'} /></span>
            </button>
            {#if newReleases.isNew(r)}
              <button class="ctl" type="button" title={t('Отметить просмотренным')} aria-label={t('Отметить просмотренным') + ' · ' + r.title} onclick={() => newReleases.markOne(r)}><Icon name="check" size={18} /></button>
            {/if}
            </div>
          {/each}
        </div>
      {/if}
    </div>
  {/if}
</div>

<style>
  .wrap {
    position: relative;
  }
  .ctl {
    position: relative;
    display: grid;
    place-items: center;
    width: 34px;
    height: 32px;
    border-radius: 8px;
    color: var(--text-2);
    transition:
      color var(--fast) var(--ease),
      transform var(--fast) var(--ease);
  }
  .ctl:hover,
  .ctl:focus-visible,
  .ctl.on {
    color: var(--text);
  }
  .badge {
    position: absolute;
    top: 1px;
    right: 0;
    min-width: 14px;
    height: 14px;
    padding: 0 3px;
    border-radius: 7px;
    background: var(--accent);
    color: var(--accent-ink);
    font-size: 9px;
    font-weight: 700;
    line-height: 14px;
    text-align: center;
  }
  .pop {
    position: absolute;
    top: calc(100% + 8px);
    right: -108px;
    z-index: 40;
    width: 330px;
    padding: 12px 6px 6px 12px;
    border-radius: 16px;
    background: var(--surface-2);
    border: 1px solid var(--border-strong);
    box-shadow: 0 18px 44px rgba(0, 0, 0, 0.5);
    transform-origin: top right;
  }
  .pop b {
    display: block;
    margin: 0 0 8px 2px;
    font-size: calc(14px * var(--fs, 1));
  }
  .entry, .tools { display:flex; align-items:center }
  .entry .row { flex:1; min-width:0 }
  .entry .ctl { flex:none }
  .tools { flex-wrap:wrap; gap:4px; margin-bottom:8px }
  .tools button { padding:6px 8px; min-height:32px; border-radius:var(--radius-s); color:var(--text-2) }
  .tools button:hover { background:var(--hover) }
  .tools button[aria-pressed=true] { color:var(--accent-ink); background:var(--accent) }
  .rows {
    display: flex;
    flex-direction: column;
    max-height: min(380px, 100dvh - 232px);
    overflow-y: auto;
    padding-right: 4px;
  }
  .row {
    display: flex;
    align-items: center;
    gap: 10px;
    padding: 5px 6px;
    border-radius: 10px;
    text-align: left;
    color: var(--text-3);
    transition: background var(--fast) var(--ease);
  }
  .row:hover,
  .row:focus-visible {
    background: var(--hover);
  }
  /* A stable action slot keeps a short play symbol from reading like text.
     The complete row remains the only button (no nested interactive target). */
  .action {
    display: grid;
    place-items: center;
    flex: none;
    width: 32px;
    height: 32px;
    color: var(--text-2);
    border-radius: var(--radius-s);
    transition: color var(--fast) var(--ease), background var(--fast) var(--ease);
  }
  .row:hover .action,
  .row:focus-visible .action {
    color: var(--text);
    background: var(--press);
  }
  .txt {
    display: flex;
    flex: 1;
    flex-direction: column;
    min-width: 0;
  }
  .t,
  .a {
    overflow: hidden;
    white-space: nowrap;
    text-overflow: ellipsis;
  }
  .t {
    font-size: calc(13px * var(--fs, 1));
    font-weight: 600;
    color: var(--text);
  }
  .a {
    font-size: calc(12px * var(--fs, 1));
  }
  .new {
    display: inline-block;
    width: 6px;
    height: 6px;
    margin: 0 6px 2px 0;
    border-radius: 50%;
    background: var(--accent);
    vertical-align: middle;
  }
  .empty {
    margin: 4px 2px 8px;
    font-size: calc(12px * var(--fs, 1));
    line-height: 1.45;
    color: var(--text-3);
  }
</style>
