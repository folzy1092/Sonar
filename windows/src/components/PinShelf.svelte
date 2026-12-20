<script lang="ts">
  // «Закреплённое» для стилей без боковой панели (COMMUNITY Э2: «Чёлка», «Вкладки в заголовке»): те же закрепы
  // (`tabs.pins`, lib/pins.svelte.ts), что в колонке Rail, — полкой первой на Главной и рядом в Медиатеке. Клик — открыть,
  // правый клик — открепить. Закрепов нет — блока нет.
  import Cover from './Cover.svelte'
  import HomeServer from './HomeServer.svelte'
  import Icon from './Icon.svelte'
  import NavIcon from './NavIcon.svelte'
  import { pins } from '../lib/pins.svelte'
  import { pinKind, type PinItem } from '../app/rail-pins'
  import { library } from '../lib/library.svelte'
  import { isTrackRef } from '../lib/services'
  import { tracksText } from '../lib/format'
  import { openRef, router } from '../app/router.svelte'
  import { wave } from '../player/my-wave.svelte'
  import { cascade } from '../lib/cascade'
  import { t } from '../lib/i18n.svelte'

  let { withHandoff = false }: { withHandoff?: boolean } = $props()
  const shown = $derived(withHandoff ? pins.shown.slice(0, 5) : pins.shown)
  const likedCount = $derived([...library.liked].filter(isTrackRef).length)

  function open(p: PinItem) {
    switch (pinKind(p.ref)) {
      case 'liked': return router.go('playlist', 'favorites')
      case 'downloads': return router.go('playlist', 'downloads')
      case 'wave': return void wave.toggle()
      case 'own': return router.go('playlist', p.ref)
      default: openRef(p.ref)
    }
  }

  function title(p: PinItem): string {
    switch (pinKind(p.ref)) {
      case 'liked': return t('Любимые')
      case 'downloads': return t('Скачанное')
      case 'wave': return t('Sonar Mix')
      default: return p.title
    }
  }

  function sub(p: PinItem): string {
    switch (pinKind(p.ref)) {
      case 'liked': return tracksText(likedCount)
      case 'wave': return t('Под твой вкус')
      case 'own': return tracksText(library.playlists.find((x) => x.id === p.ref)?.track_count ?? 0)
      case 'album': return t('Альбом')
      case 'artist': return t('Исполнитель')
      case 'downloads': return t('Скачанные треки')
      default: return t('Плейлист')
    }
  }
</script>

{#if shown.length || withHandoff}
  <section class="block pins" class:with-handoff={withHandoff}>
    <h2>{t('Закреплённое')}</h2>
    <ul use:cascade={shown.map((p) => p.ref).join('|')}>
      {#each shown as p (p.ref)}
        {@const kind = pinKind(p.ref)}
        <li>
          <button
            class="pin press"
            title={t('Открепить правым кликом')}
            onclick={() => open(p)}
            oncontextmenu={(e) => {
              e.preventDefault()
              pins.toggle(p)
            }}
          >
            {#if kind === 'liked'}
              <span class="art"><NavIcon name="heart" active size={22} /></span>
            {:else if kind === 'downloads'}
              <span class="art"><Icon name="cloudDown" size={22} /></span>
            {:else if kind === 'wave'}
              <span class="art" class:on={wave.active}><Icon name="waveform" size={22} /></span>
            {:else}
              <Cover url={p.cover} size={48} radius={kind === 'artist' ? '50%' : 'var(--radius-s)'} />
            {/if}
            <span class="meta"><b>{title(p)}</b><small>{sub(p)}</small></span>
          </button>
        </li>
      {/each}
      {#if withHandoff}<li class="handoff"><HomeServer /></li>{/if}
    </ul>
  </section>
{/if}

<style>
  .pins {
    margin-top: var(--section-gap);
  }
  h2 {
    margin: 0 0 var(--head-gap, var(--sp-3));
    font-size: calc(var(--fs-sub) * var(--fs, 1));
  }
  ul {
    margin: 0;
    padding: 0;
    list-style: none;
    display: grid;
    grid-template-columns: repeat(auto-fill, minmax(calc(var(--card-w) + var(--sp-7)), 1fr));
    gap: var(--sp-2);
  }
  .with-handoff { container-type: inline-size; }
  .with-handoff:not(:has(.pin, .handoff > :global(.resume))) { display: none; }
  /* Пустое место между полкой и очередью не растягивает закрепы. */
  .with-handoff ul { --pin-width: 232px; grid-template-columns: repeat(3, minmax(0, var(--pin-width))); }
  /* Место №6 остаётся в правом краю, даже если на первой строке нет закрепов. */
  .with-handoff ul:has(.handoff > :global(.resume)) { grid-auto-rows: minmax(calc(max(48px, var(--ctl-l)) + 2 * var(--sp-2)), auto); }
  .handoff {
    animation: none;
    display: none;
    min-width: 0;
    grid-column: 3;
    grid-row: 2;
  }
  .handoff:has(> :global(.resume)) { display: block; }
  @container (width < 712px) {
    .with-handoff ul { grid-template-columns: repeat(2, minmax(0, var(--pin-width))); }
    .handoff { grid-column: 2; grid-row: 3; }
  }
  @container (width < 472px) {
    .with-handoff ul { grid-template-columns: minmax(0, var(--pin-width)); }
    .handoff { grid-column: 1; grid-row: auto; }
  }
  .pin {
    width: 100%;
    display: flex;
    align-items: center;
    gap: var(--sp-3);
    padding: var(--sp-2);
    border-radius: var(--radius-l);
    background: var(--plate);
    text-align: left;
    transition: background var(--fast) var(--ease);
  }
  .pin:hover {
    background: var(--hover);
  }
  .art {
    display: grid;
    place-items: center;
    flex: none;
    width: var(--ctl-l);
    height: var(--ctl-l);
    border-radius: var(--radius-s);
    background: color-mix(in srgb, var(--accent) 18%, var(--surface-1));
    color: var(--accent);
  }
  .art.on {
    background: var(--accent);
    color: var(--accent-ink);
  }
  .meta {
    min-width: 0;
    display: flex;
    flex-direction: column;
  }
  .meta b,
  .meta small {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .meta small {
    color: var(--text-3);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
  }
</style>
