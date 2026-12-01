<script lang="ts">
  // Чарты Sonar (`GET /charts`, этап 8; COMMUNITY Э3): три колонки «Топ недели · Растут · Новое в Sonar» — на странице
  // «Вместе»; `compact` — ряд «Топ недели» карточками на Главной. Пусто — блока нет. Данные — homeServer.charts.
  import Cover from './Cover.svelte'
  import { homeServer, asTrack, type ChartTrack } from '../lib/home-server.svelte'
  import { player } from '../player/player.svelte'
  import { cascade } from '../lib/cascade'
  import { t, tn } from '../lib/i18n.svelte'

  /** `flush` — без своего верхнего отступа: на странице «Вместе» его даёт раскладка страницы. */
  let { compact = false, flush = false }: { compact?: boolean; flush?: boolean } = $props()

  $effect(() => {
    if (!homeServer.charts) void homeServer.load(true)
  })

  const columns = $derived(
    homeServer.charts
      ? ([
          ['Топ недели', homeServer.charts.week],
          ['Растут', homeServer.charts.rising],
          ['Новое в Sonar', homeServer.charts.fresh],
        ] as const).filter(([, list]) => list.length)
      : [],
  )
  const week = $derived(homeServer.charts?.week.slice(0, 6) ?? [])
  const listeners = (n: number) => `${n} ${tn(n, ['слушатель', 'слушателя', 'слушателей'])}`

  function play(list: readonly ChartTrack[], i: number, title: string) {
    void player.playList(list.map(asTrack), i, null, t(title))
  }
</script>

{#if compact}
  {#if week.length}
    <section class="block">
      <h2>{t('Топ недели в Sonar')}</h2>
      <ol class="strip" use:cascade>
        {#each week as tr, i (tr.ref)}
          <li>
            <button class="tile press" onclick={() => play(week, i, 'Топ недели')} title={`${tr.title} — ${tr.artist}`}>
              <span class="art"><Cover url={tr.cover_url} size={64} /><span class="pos">{i + 1}</span></span>
              <span class="meta"><b>{tr.title}</b><small>{tr.artist}</small></span>
            </button>
          </li>
        {/each}
      </ol>
    </section>
  {/if}
{:else if columns.length}
  <section class="block charts" class:flush>
    <h2>{t('Чарты Sonar')}</h2>
    <div class="cols">
      {#each columns as [title, list] (title)}
        <div class="col">
          <h3>{t(title)}</h3>
          <ol use:cascade>
            {#each list.slice(0, 5) as tr, i (tr.ref)}
              <li>
                <button class="row" onclick={() => play(list, i, title)}>
                  <span class="n">{i + 1}</span>
                  <Cover url={tr.cover_url} size={36} />
                  <span class="meta"><b>{tr.title}</b><small>{tr.artist} · {listeners(tr.listeners)}</small></span>
                </button>
              </li>
            {/each}
          </ol>
        </div>
      {/each}
    </div>
  </section>
{/if}

<style>
  .block {
    margin-top: var(--section-gap);
  }
  .block.flush {
    margin-top: 0;
  }
  h2 {
    margin: 0 0 var(--head-gap, var(--sp-3));
    font-size: calc(var(--fs-sub) * var(--fs, 1));
  }
  .cols {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(calc(var(--card-w, 180px) + var(--sp-8)), 1fr));
    gap: var(--sp-5);
  }
  h3 {
    margin: 0 0 var(--sp-2);
    font-size: calc(var(--fs-2) * var(--fs, 1));
    color: var(--text-2);
  }
  ol {
    margin: 0;
    padding: 0;
    list-style: none;
    display: grid;
    gap: var(--sp-1);
  }
  .row {
    width: 100%;
    display: flex;
    align-items: center;
    gap: var(--sp-2);
    padding: var(--sp-1);
    border-radius: var(--radius-s);
    text-align: left;
    transition: background var(--fast) var(--ease);
  }
  .row:hover,
  .tile:hover {
    background: var(--hover);
  }
  .n {
    width: var(--sp-5);
    color: var(--text-3);
    font-variant-numeric: tabular-nums;
    text-align: right;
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
  /* компактный ряд: карточки с местом на обложке */
  .strip {
    grid-template-columns: repeat(auto-fill, minmax(calc(var(--card-w) + var(--sp-6)), 1fr));
    gap: var(--sp-2);
  }
  .tile {
    width: 100%;
    display: flex;
    align-items: center;
    gap: var(--sp-3);
    padding: var(--sp-2);
    border-radius: var(--radius-l);
    text-align: left;
    transition: background var(--fast) var(--ease);
  }
  .art {
    position: relative;
    flex: none;
  }
  .pos {
    position: absolute;
    left: calc(-1 * var(--sp-1));
    bottom: calc(-1 * var(--sp-1));
    min-width: var(--sp-5);
    padding: 0 var(--sp-1);
    border-radius: 999px;
    background: var(--surface-1);
    color: var(--text);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
    font-weight: 700;
    font-variant-numeric: tabular-nums;
    text-align: center;
  }
</style>
