<script lang="ts">
  // Чарты Sonar (`GET /charts`, этап 8; COMMUNITY Э3). На странице «Сообщество» — три колонки треков «Топ недели · Растут ·
  // Новое в Sonar»; `home` — Главная (ROADMAP «Главная ниже героя»): «Треки · Плейлисты · Исполнители · Альбомы»
  // (плейлисты — `GET /community/playlists`). Пустая колонка не рисуется, пусто всё — блока нет.
  import Cover from './Cover.svelte'
  import { homeServer, asTrack, artistRefOf, type ChartTrack } from '../lib/home-server.svelte'
  import { community } from '../lib/community.svelte'
  import { api } from '../lib/api'
  import { player } from '../player/player.svelte'
  import { router, openRef } from '../app/router.svelte'
  import { cascade } from '../lib/cascade'
  import { t, tn } from '../lib/i18n.svelte'
  import { toast } from '../lib/toast.svelte'
  import { untrack } from 'svelte'

  const PER_COLUMN = 5

  /** `flush` — без своего верхнего отступа: на странице «Сообщество» его даёт раскладка страницы. */
  let { home = false, flush = false }: { home?: boolean; flush?: boolean } = $props()

  // `untrack`: загрузки читают своё состояние — без него ответ перезапускал бы эффект и упавший запрос уходил повторно
  $effect(() => {
    const onHome = home
    untrack(() => {
      if (!homeServer.charts) void homeServer.load(true)
      if (onHome) void community.loadPlaylists()
    })
  })

  type Row = { key: string; title: string; sub: string; cover: string | null; round?: boolean; go: () => void }
  type Column = { title: string; rows: Row[] }

  const listeners = (n: number) => `${n} ${tn(n, ['слушатель', 'слушателя', 'слушателей'])}`

  function play(list: readonly ChartTrack[], i: number, title: string) {
    void player.playList(list.map(asTrack), i, null, t(title))
  }

  let opening = false

  /** Аватара и ref исполнителя у сервера нет — ref берём из карточки его трека; не нашли — играем этот трек. */
  async function openArtist(name: string, trackRef: string) {
    if (opening) return // медленная сеть и повторные клики — одна страница, а не стопка
    opening = true
    try {
      const { tracks } = await api.fillTracks([trackRef]).catch(() => ({ tracks: [] }))
      const ref = artistRefOf(tracks[0], name)
      if (ref) openRef(ref)
      else if (tracks[0]) void player.playList([tracks[0]], 0, null, t('Исполнители'))
      else toast.show(t('Не получилось открыть исполнителя'))
    } finally {
      opening = false
    }
  }

  function trackRows(list: readonly ChartTrack[], title: string): Row[] {
    return list.slice(0, PER_COLUMN).map((tr, i) => ({
      key: tr.ref,
      title: tr.title,
      sub: `${tr.artist} · ${listeners(tr.listeners)}`,
      cover: tr.cover_url,
      go: () => play(list, i, title),
    }))
  }

  const columns = $derived.by((): Column[] => {
    const c = homeServer.charts
    if (!c) return []
    const all: Column[] = home
      ? [
          { title: 'Треки', rows: trackRows(c.week, 'Топ недели') },
          {
            title: 'Плейлисты',
            rows: (community.playlists ?? []).slice(0, PER_COLUMN).map((p) => ({
              key: p.code,
              title: p.title,
              sub: `${p.owner?.display_name || p.owner?.username || 'Sonar'} · ${p.track_count} ${tn(p.track_count, ['трек', 'трека', 'треков'])}`,
              cover: p.covers[0] ?? null,
              go: () => router.go('shared', p.code),
            })),
          },
          {
            title: 'Исполнители',
            rows: (c.artists ?? []).slice(0, PER_COLUMN).map((a) => ({
              key: a.name,
              title: a.name,
              sub: listeners(a.listeners),
              cover: a.cover_url,
              round: true,
              go: () => void openArtist(a.name, a.track_ref),
            })),
          },
          {
            title: 'Альбомы',
            rows: (c.albums ?? []).slice(0, PER_COLUMN).map((a) => ({
              key: a.ref,
              title: a.title,
              sub: `${a.artist} · ${listeners(a.listeners)}`,
              cover: a.cover_url,
              go: () => openRef(a.ref),
            })),
          },
        ]
      : [
          { title: 'Топ недели', rows: trackRows(c.week, 'Топ недели') },
          { title: 'Растут', rows: trackRows(c.rising, 'Растут') },
          { title: 'Новое в Sonar', rows: trackRows(c.fresh, 'Новое в Sonar') },
        ]
    return all.filter((col) => col.rows.length)
  })
</script>

{#if columns.length}
  <section class="block charts" class:flush class:home>
    <h2>{t('Чарты Sonar')}</h2>
    <div class="cols">
      {#each columns as col (col.title)}
        <div class="col">
          <h3>{t(col.title)}</h3>
          <ol use:cascade>
            {#each col.rows as r, i (r.key)}
              <li>
                <button class="row" onclick={r.go} title={`${r.title} · ${r.sub}`}>
                  <span class="n">{i + 1}</span>
                  <Cover url={r.cover} size={36} radius={r.round ? '50%' : undefined} />
                  <span class="meta"><b>{r.title}</b><small>{r.sub}</small></span>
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
  /* колонка грида не шире своей доли: длинное название режется многоточием, а не залезает на соседнюю */
  .col {
    min-width: 0;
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
    grid-template-columns: minmax(0, 1fr);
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
    flex: none;
    width: var(--sp-5);
    color: var(--text-3);
    font-variant-numeric: tabular-nums;
    text-align: right;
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
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .meta small {
    color: var(--text-3);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
  }
</style>
