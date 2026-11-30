<script lang="ts">
  // Главная с сервером (этап 8): плашка «Продолжить с iPhone» (только предлагает — сама ничего не включает) и чарты
  // Sonar тремя колонками: «Топ недели», «Растут», «Новое в Sonar». Без входа и в офлайне блока нет.
  import Cover from './Cover.svelte'
  import Icon from './Icon.svelte'
  import { asTrack, homeServer, shouldOffer, type ChartTrack } from '../lib/home-server.svelte'
  import { player } from '../player/player.svelte'
  import { cascade } from '../lib/cascade'
  import { t, tn } from '../lib/i18n.svelte'

  $effect(() => {
    void homeServer.load()
    // окно вернули из трея / развернули — Главная смонтирована давно, «Продолжить с …» могло устареть
    const again = () => {
      if (document.visibilityState === 'visible') void homeServer.load(true)
    }
    document.addEventListener('visibilitychange', again)
    window.addEventListener('focus', again)
    return () => {
      document.removeEventListener('visibilitychange', again)
      window.removeEventListener('focus', again)
    }
  })

  const offer = $derived(
    homeServer.elsewhere && homeServer.elsewhere.updated_at > homeServer.dismissedAt && shouldOffer(homeServer.elsewhere, player.current?.ref ?? null, Date.now())
      ? homeServer.elsewhere
      : null,
  )
  const deviceName = $derived(
    offer?.device.platform === 'ios' ? 'iPhone' : offer?.device.platform === 'android' ? 'Android' : (offer?.device.name ?? t('другого устройства')),
  )

  async function resume() {
    if (!offer) return
    const st = offer.state
    await player.playList([asTrack({ ref: st.ref, ...st.track })], 0, null, t('Продолжено с {device}', { device: deviceName }), st.position_ms ?? 0)
    homeServer.dismissedAt = offer.updated_at
  }

  const columns = $derived(
    homeServer.charts
      ? ([
          ['Топ недели', homeServer.charts.week],
          ['Растут', homeServer.charts.rising],
          ['Новое в Sonar', homeServer.charts.fresh],
        ] as const).filter(([, list]) => list.length)
      : [],
  )

  function play(list: readonly ChartTrack[], i: number, title: string) {
    void player.playList(list.map(asTrack), i, null, t(title))
  }
</script>

{#if offer}
  <div class="resume">
    <Cover url={offer.state.track?.cover_url ?? null} size={44} />
    <span class="text">
      <b>{t('Продолжить с {device}', { device: deviceName })}</b>
      <small>{offer.state.track?.title} · {offer.state.track?.artist}</small>
    </span>
    <button class="pill primary" onclick={resume}><Icon name="play" size={14} />{t('Продолжить')}</button>
    <button class="x" title={t('Скрыть')} aria-label={t('Скрыть')} onclick={() => offer && (homeServer.dismissedAt = offer.updated_at)}><Icon name="x" size={15} /></button>
  </div>
{/if}

{#if columns.length}
  <section class="block charts">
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
                  <span class="meta"><b>{tr.title}</b><small>{tr.artist} · {tr.listeners} {tn(tr.listeners, ['слушатель', 'слушателя', 'слушателей'])}</small></span>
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
  .resume {
    display: flex;
    align-items: center;
    gap: var(--sp-3);
    padding: var(--sp-2) var(--sp-3);
    margin-bottom: var(--section-gap, var(--sp-6));
    border-radius: var(--radius-l);
    background: var(--plate);
  }
  .text {
    flex: 1;
    min-width: 0;
    display: flex;
    flex-direction: column;
  }
  .text small {
    color: var(--text-3);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .pill {
    display: inline-flex;
    align-items: center;
    gap: var(--sp-1);
    height: var(--ctl-s);
    padding: 0 var(--sp-3);
    border-radius: 999px;
    font-weight: 600;
  }
  .pill.primary {
    background: var(--accent);
    color: var(--accent-ink);
  }
  .x {
    display: grid;
    place-items: center;
    width: var(--ctl-s);
    height: var(--ctl-s);
    border-radius: 999px;
    color: var(--text-3);
  }
  .x:hover {
    background: var(--hover);
    color: var(--text);
  }
  h2 {
    margin: 0 0 var(--head-gap, var(--sp-3));
    font-size: calc(var(--fs-sub) * var(--fs, 1));
  }
  .cols {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(calc(var(--card-w, 180px) + var(--sp-8)), 1fr));
    gap: var(--sp-5, 24px);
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
  .row:hover {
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
</style>
