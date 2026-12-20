<script lang="ts">
  import type { Track } from '../lib/api'
  import { trackArtists } from '../lib/home-mixes'
  import { recentColumns, recentLayoutForColumns } from '../lib/home-clock'
  import { hscroll } from '../lib/hscroll'
  import { trackMenu } from '../lib/menu.svelte'
  import { t } from '../lib/i18n.svelte'
  import { openRef, router } from '../app/router.svelte'
  import { formatTime, player } from '../player/player.svelte'
  import Cover from '../components/Cover.svelte'
  import Icon from '../components/Icon.svelte'

  let { tracks }: { tracks: Track[] } = $props()
  let width = $state(0)
  // Ширина меняется каждый пиксель; раскладка и срез только при смене числа столбцов.
  const columns = $derived(recentColumns(width))
  const layout = $derived(recentLayoutForColumns(tracks.length, columns))
  const visible = $derived(tracks.slice(0, layout.visible))
  function play(index: number) {
    void player.playList(visible, index, 'recent', t('Недавнее'))
  }
  function context(e: MouseEvent, track: Track) {
    e.preventDefault()
    const anchor = (e.currentTarget as HTMLElement).querySelector<HTMLButtonElement>('.more')
    anchor?.focus({ preventScroll: true })
    trackMenu.open({ track }, e.clientX, e.clientY, anchor)
  }
</script>

{#if tracks.length}
  <section class="recent" bind:clientWidth={width}>
    <h2><button class="heading" onclick={() => router.go('mix', 'recent')}>{t('Недавнее')} <Icon name="chevronRight" size={18} /></button></h2>
    <ol use:hscroll={{ wheel: true }} style:--rows={layout.rows} style:--columns={layout.columns} class:single={visible.length === 1}>
      {#each visible as track, index (track.ref)}
        {@const title = track.title.trim() || t('Неизвестный трек')}
        <li oncontextmenu={(e) => context(e, track)}>
          <button class="cover" title={title} aria-label={title} onclick={() => play(index)}>
            <Cover url={track.cover_url} size={40} source={track.ref} />
          </button>
          <div class="meta">
            <button class="name" title={title} onclick={() => play(index)}>{title}</button>
            <div class="artists">
              {#each trackArtists(track) as a, n}
                {#if n}, {/if}{#if a.ref}<button title={a.name} onclick={() => openRef(a.ref)}>{a.name}</button>{:else}{a.name}{/if}
              {:else}{t('Неизвестный исполнитель')}{/each}
            </div>
          </div>
          <span class="time">{Number.isFinite(track.duration_ms) && track.duration_ms > 0 ? formatTime(track.duration_ms) : '—'}</span>
          <button class="more" aria-label={t('Меню трека')} title={t('Меню трека')} onclick={(e) => trackMenu.openAt({ track }, e.currentTarget)}>
            <Icon name="dots" size={16} />
          </button>
        </li>
      {/each}
    </ol>
  </section>
{/if}

<style>
  .recent { margin-top: var(--section-gap); }
  h2 { margin: 0 0 var(--head-gap); font-size: calc(var(--fs-sub) * var(--fs, 1)); }
  .heading { display: inline-flex; align-items: center; gap: var(--sp-2); font: inherit; }
  ol { padding: 0; margin: 0; list-style: none; display: grid; grid-auto-flow: column;
    /* У колонок за границей окна та же ширина, что и у первых видимых. */
    grid-auto-columns: calc((100% + 8px) / var(--columns) - 8px);
    overflow-x: auto; overflow-y: hidden; scrollbar-width: none;
    grid-template-rows: repeat(var(--rows), auto); column-gap: 8px; }
  ol::-webkit-scrollbar { display: none; }
  ol.single { max-width: 360px; grid-auto-columns: 100%; }
  li { min-width: 0; min-height: 56px; padding: 0 var(--sp-2); display: grid;
    grid-template-columns: 40px minmax(0, 1fr) max-content max-content; align-items: center;
    column-gap: var(--sp-2); border-radius: var(--radius-m); }
  li:hover, li:focus-within { background: var(--hover); }
  button:focus-visible { outline: 2px solid currentColor; outline-offset: -2px; }
  button:active { background: var(--press); }
  .cover, .more { display: grid; place-items: center; border-radius: var(--radius-s); }
  .more { width: 28px; height: 32px; color: var(--text-2); }
  .meta, .artists { min-width: 0; }
  .name, .artists { overflow: hidden; white-space: nowrap; text-overflow: ellipsis; text-align: left; }
  .name { max-width: 100%; display: block; font-weight: 600; }
  .artists, .time { font-size: calc(var(--fs-meta) * var(--fs, 1)); color: var(--text-2); }
  .artists button { color: inherit; }
  .artists button:hover, .name:hover { text-decoration: underline; }
  .time { font-variant-numeric: tabular-nums; white-space: nowrap; }
</style>
