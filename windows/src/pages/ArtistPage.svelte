<script lang="ts">
  import { cascade } from '../lib/cascade'
  import { indicator } from '../lib/indicator'
  // Исполнитель (pc/Screenshot_19): круглый аватар, имя, подписчики; Слушать · Подписаться ·
  // перемешать · в очередь; «Треки» (все, с сортировкой), «Альбомы» и у SoundCloud — «Репосты». «Подписаться» = лайк исполнителя (вкладка
  // «Исполнители» в медиатеке). Шапка окрашивается в цвет аватара (как тема под обложку).
  import CollectionHeader from '../components/CollectionHeader.svelte'
  import EmptyState from '../components/EmptyState.svelte'
  import Icon from '../components/Icon.svelte'
  import SourceIcon from '../components/SourceIcon.svelte'
  import Tile from '../components/Tile.svelte'
  import ArtistTasteSeg from '../components/ArtistTasteSeg.svelte'
  import TrackRow from '../components/TrackRow.svelte'
  import { api, errorText, type Album, type Artist, type ArtistTrack, type Track } from '../lib/api'
  import { compact, dateLong } from '../lib/format'
  import { groupAlbums } from '../lib/artist-albums'
  import { lang, t, tn } from '../lib/i18n.svelte'
  import { byId, serviceOf } from '../lib/services'
  import { library } from '../lib/library.svelte'
  import { openRef, router } from '../app/router.svelte'
  import { player } from '../player/player.svelte'
  import { colorOf } from '../theme/theme.svelte'
  import { css, themeFrom } from '../theme/palette'
  import { pins } from '../lib/pins.svelte'
  import { saveCover } from '../lib/cover-save'
  import { offline } from '../lib/offline.svelte'
  import { mapApi, type Neighbor } from '../lib/artist-map/api'
  import { mergeSimilar, neighborArtists } from '../lib/artist-similar'
  import { relogin } from '../lib/sc-relogin'
  import RefreshButton from '../components/RefreshButton.svelte'
  import { addedKeys, freshIn } from '../lib/fresh-rows'
  import { newReleases } from '../lib/new-releases.svelte'

  const ref = router.param ?? ''
  /** Сервис исполнителя по ref (lib/services); не распознан — Яндекс, как раньше. */
  const svc = byId(serviceOf(ref)) ?? byId('ym')!
  let artist = $state<Artist | null>(null)
  /** Под именем — одна строка чисел (IOS_COMPACT §4): «71,6 тыс. слушателей · 109,3 тыс. подписчиков»; чего у
   *  сервиса нет — не показываем. Аватар — квадратный, как у сервиса. */
  function artistStats(x: Artist): string {
    const parts: string[] = []
    if (x.listeners) parts.push(`${compact(x.listeners)} ${tn(x.listeners, ['слушатель', 'слушателя', 'слушателей'])}`)
    if (x.followers) parts.push(`${compact(x.followers)} ${tn(x.followers, ['подписчик', 'подписчика', 'подписчиков'])}`)
    return parts.join(' · ')
  }
  // закреплён в панели — имя и аватар там обновляются с открытой страницы
  $effect(() => {
    if (artist) pins.refresh({ ref: artist.ref, title: artist.name, cover: artist.avatar_url })
  })
  let top = $state<Track[]>([])
  /** Все треки (решение владельца 2026-11-16: вместо «Популярных» — все, сортировка на выбор). */
  let all = $state.raw<ArtistTrack[] | null>(null)
  let allFailed = $state(false)
  let albums = $state<Album[]>([])
  const groups = $derived(groupAlbums(albums))
  const LOCALES = { ru: 'ru-RU', en: 'en-US', uk: 'uk-UA', es: 'es-ES', de: 'de-DE', pl: 'pl-PL' } as const
  /** Что исполнитель репостнул (только SoundCloud): свёрнуто — первые REPOSTS_FOLD, по кнопке — все. */
  let reposts = $state.raw<Track[]>([])
  const REPOSTS_FOLD = 5
  let repostsOpen = $state(false)
  const repostsShown = $derived(repostsOpen ? reposts : reposts.slice(0, REPOSTS_FOLD))
  let error = $state<string | null>(null)
  let tint = $state<string | null>(null)

  type SortId = 'plays' | 'title' | 'released' | 'duration' | 'likes'
  const SORTS: { id: SortId; label: string; asc: boolean }[] = [
    { id: 'plays', label: 'Прослушивания', asc: false },
    { id: 'title', label: 'Название', asc: true },
    { id: 'released', label: 'Дата выхода', asc: false },
    { id: 'duration', label: 'Длительность', asc: false },
    { id: 'likes', label: 'Лайки', asc: false },
  ]
  let sortId = $state<SortId>('plays')
  let asc = $state(false)
  /** Сколько строк видно: свёрнуто — 10, развёрнуто — догружаем по 100 при прокрутке. */
  const FOLD = 10
  let limit = $state(FOLD)

  const followed = $derived(library.isLiked(ref))
  const context = `artist:${ref}`
  const base = $derived<ArtistTrack[]>(all ?? top.map((t) => ({ ...t, likes: null, released: null })))
  /** Числа прослушиваний нет (Spotify), а даты выхода есть — «Прослушивания» не показываем, по умолчанию «Дата выхода».
   *  Яндекс тоже без числа, но его порядок уже «по популярности» — для него кнопка остаётся. */
  const hasPlayCounts = $derived(base.some((track) => track.plays != null))
  const noPlays = $derived(!!all && svc.id !== 'ym' && !hasPlayCounts && all.some((t) => t.released))
  // сортировки, для которых нет данных (лайки у Яндекса), не показываем
  const sorts = $derived(
    SORTS.filter((s) =>
      !all
        ? s.id !== 'likes' && s.id !== 'released'
        : s.id === 'likes'
          ? all.some((t) => t.likes != null)
          : s.id === 'released'
            ? all.some((t) => t.released)
            : s.id === 'plays'
              ? !noPlays
              : true,
    ),
  )
  /** Сортировку выбрал сам пользователь — пока её кнопка на месте, автоматически не меняем. */
  let picked = false
  $effect(() => {
    // «Прослушивания» могли нажать до загрузки `all`; когда кнопка пропала (`noPlays`), текущая сортировка
    // не должна оставаться вне `sorts` — иначе ни одна кнопка не подсвечена.
    if (noPlays && sortId === 'plays' && (!picked || !sorts.some((s) => s.id === 'plays'))) {
      sortId = 'released'
      asc = false
    }
  })
  /** Подпись справа в строке под выбранную сортировку: дата выхода или число лайков; остальное в строке и так видно. */
  function statOf(tr: ArtistTrack): { stat?: string; title?: string } {
    if (sortId === 'released') return tr.released ? { stat: dateLong(tr.released) } : {}
    if (sortId === 'likes' && tr.likes != null)
      return { stat: compact(tr.likes), title: `${tr.likes.toLocaleString(LOCALES[lang()])} ${tn(tr.likes, ['лайк', 'лайка', 'лайков'])}` }
    return {}
  }
  const sorted = $derived.by(() => {
    const list = base.slice()
    // у Яндекса нет числа прослушиваний — его порядок уже «по популярности», не трогаем
    if (sortId === 'plays' && !hasPlayCounts) return asc ? list.reverse() : list
    const k = (t: ArtistTrack): number | string | null =>
      sortId === 'plays'
        ? (t.plays ?? null)
        : sortId === 'likes'
          ? t.likes
          : sortId === 'duration'
            ? t.duration_ms
            : sortId === 'released'
              ? t.released
              : t.title
    list.sort((a, b) => {
      const x = k(a)
      const y = k(b)
      if (x == null || y == null) return x == null ? (y == null ? 0 : 1) : -1 // пустые — всегда в конце
      const c = typeof x === 'string' ? x.localeCompare(y as string, 'ru', { numeric: true }) : x - (y as number)
      return asc ? c : -c
    })
    return list
  })
  const shown = $derived(sorted.slice(0, limit))
  const expanded = $derived(limit > FOLD)

  function pickSort(id: SortId) {
    picked = true
    if (id === sortId) asc = !asc
    else {
      sortId = id
      asc = SORTS.find((s) => s.id === id)!.asc
    }
  }

  /** Подгрузка следующей сотни, когда низ списка показался на экране. */
  function more(node: HTMLElement) {
    const io = new IntersectionObserver(
      (e) => {
        if (e[0]?.isIntersecting) limit = Math.min(limit + 100, sorted.length)
      },
      { rootMargin: '600px' },
    )
    io.observe(node)
    return { destroy: () => io.disconnect() }
  }

  type Page = { artist: Artist; top: Track[]; albums: Album[] }
  function show(p: Page) {
    artist = p.artist
    top = p.top
    albums = p.albums
    if (p.artist.avatar_url)
      void colorOf(p.artist.avatar_url).then((c) => (tint = c ? css(themeFrom(c).accent, 0.22) : null))
  }
  /** Сервис не ответил, страница — из сохранённого (PACK_3 §2.5): сверху тихая строка, у SoundCloud — «Войти заново». */
  let saved = $state(false)
  api
    .artistPage(ref)
    .then(show)
    .catch(async (e) => {
      // в офлайне — прежнее поведение: сеть закрыта нарочно, «не отвечает» было бы враньём
      const p = offline.on ? null : await api.artistPageSaved(ref).catch(() => null)
      if (!p) return void (error = errorText(e, 'list'))
      saved = true
      show(p)
    })
  api
    .artistTracks(ref)
    .then((l) => (all = l))
    .catch(() => (allFailed = true))
  // «Похожие» (IOS_COMPACT §4): общие треки по карте исполнителей, потом похожие сервиса; не вышло — раздела нет
  // соседи этого исполнителя, а не вся карта (её разбор — секунды на большой медиатеке)
  let neighbors = $state<Neighbor[]>([])
  let serviceSimilar = $state<Artist[]>([])
  let neighborsFor = ''
  $effect(() => {
    const name = artist?.name
    if (!name || offline.on || neighborsFor === name) return
    neighborsFor = name
    mapApi.neighbors(name, 50).then((l) => (neighbors = l)).catch(() => {})
  })
  if (!offline.on) api.artistSimilar(ref).then((l) => (serviceSimilar = l)).catch(() => {})
  const similar = $derived(mergeSimilar(neighborArtists(neighbors, ref), serviceSimilar, ref))
  if (svc.id === 'sc')
    api
      .artistReposts(ref)
      .then((l) => (reposts = l))
      .catch(() => (reposts = [])) // репосты — дополнение: не открылись — раздела просто нет
  void library.load()

  /** Строки, которых не было до «Обновить», — встают каскадом; остальные стоят на месте. */
  let fresh = $state.raw<ReadonlyMap<string, number>>(new Map())
  /** «Обновить» / F5 (COMMUNITY Э9): всё заново из сервиса (своих кэшей страниц нет), старое видно до подмены.
   *  Шапка не открылась — ошибка уходит в тост кнопки, страница остаётся; дополнения — что успело. */
  async function refresh() {
    const page = await api.artistPage(ref)
    const before = base.map((x) => x.ref)
    const [list, reps, sim] = await Promise.all([
      api.artistTracks(ref).catch(() => null),
      svc.id === 'sc' ? api.artistReposts(ref).catch(() => null) : Promise.resolve(null),
      api.artistSimilar(ref).catch(() => null),
    ])
    saved = false
    neighborsFor = '' // соседи по карте — тоже заново
    show(page)
    if (list) {
      all = list
      allFailed = false
    }
    if (reps) reposts = reps
    if (sim) serviceSimilar = sim
    fresh = addedKeys(before, base.map((x) => x.ref))
    // вышел трек минуту назад — колокольчик узнаёт сразу, а не через 3 часа (не чаще раза в 5 минут)
    newReleases.checkAfterPage()
  }
</script>

{#if error}
  <EmptyState icon="user" title={t('Не получилось открыть исполнителя')} text={error} />
{:else if !artist}
  <div class="loading"><div class="sk round"></div><div class="sk line"></div></div>
{:else}
  {@const a = artist}
  <div class="tint" class:on={!!tint} style:--artist-tint={tint ?? 'transparent'} aria-hidden="true"></div>
  <CollectionHeader
    title={a.name}
    image={a.avatar_url}
    icon="user"
    meta={artistStats(a) || undefined}
    {context}
    disabled={!sorted.length}
    onplay={() => player.playList(sorted, 0, context, a.name)}
    onshuffle={() => player.playShuffled(sorted, context, a.name)}
    onqueue={() => player.addToQueue(sorted, false)}
  >
    {#snippet subtitle()}<span class="svc">{t(svc.name)}<SourceIcon service={svc.id} size={15} plain /></span>{/snippet}
    {#snippet actions()}
      <button class="tool" class:on={followed} onclick={() => library.toggleLike(a)}>
        <Icon name={followed ? 'check' : 'plus'} size={15} /> {followed ? t('Вы подписаны') : t('Подписаться')}
      </button>
      <ArtistTasteSeg name={a.name} />
      <button
        class="tool plain"
        aria-label={pins.has(a.ref) ? t('Открепить от панели') : t('Закрепить в панели')}
        title={pins.has(a.ref) ? t('Открепить от панели') : t('Закрепить в панели')}
        onclick={() => pins.toggle({ ref: a.ref, title: a.name, cover: a.avatar_url })}
      >
        <Icon name="pin" size={16} filled={pins.has(a.ref)} />
      </button>
      <RefreshButton plain onrefresh={refresh} />
      {#if a.avatar_url?.startsWith('https://') && !offline.on}
        <button class="tool plain" aria-label={t('Скачать аватар')} title={t('Скачать аватар')} onclick={() => saveCover(a.avatar_url, a.name, t('Сохранить аватар'))}>
          <Icon name="photo" size={16} />
        </button>
      {/if}
    {/snippet}
  </CollectionHeader>

  {#if saved}
    <p class="saved">
      {t('{service} не отвечает — показываю сохранённое', { service: t(svc.name) })}
      {#if svc.id === 'sc'}<button class="relog" onclick={() => relogin()}>{t('Войти заново')}</button>{/if}
    </p>
  {/if}

  <section>
    <div class="h">
      <h2>{t('Треки')}{#if all}<span class="count">{all.length}</span>{/if}</h2>
      {#if !all && !allFailed}<span class="wait">{t('загружаю все…')}</span>{/if}
    </div>
    {#if base.length > 1}
      <div class="sorts" use:indicator={{ key: `${sortId}${sorts.length}`, kind: 'pill' }}>
        {#each sorts as s (s.id)}
          {@const label = s.id === 'plays' && !hasPlayCounts ? t('Популярное') : t(s.label)}
          <button
            class="sort"
            class:on={sortId === s.id}
            class:asc={sortId === s.id && asc}
            title={sortId === s.id ? t('Ещё раз — обратный порядок') : t('Сортировать: {what}', { what: label.toLowerCase() })}
            onclick={() => pickSort(s.id)}
          >
            {label}
            {#if sortId === s.id}<span class="dir"><Icon name="chevronDown" size={13} /></span>{/if}
          </button>
        {/each}
      </div>
    {/if}
    {#key `${sortId}${asc}`}
      <div data-library-rows>
        {#each shown as tr, i (tr.ref)}
          {@const s = statOf(tr)}
          <div in:freshIn={{ fresh, key: tr.ref }}>
            <TrackRow track={tr} index={i} variant="top" stat={s.stat} statTitle={s.title} onplay={() => player.playList(sorted, i, context, a.name)} />
          </div>
        {:else}
          <p class="none">{t('Треков нет.')}</p>
        {/each}
      </div>
    {/key}
    {#if expanded && limit < sorted.length}<div class="more" use:more></div>{/if}
    {#if sorted.length > FOLD}
      <button class="all" onclick={() => (limit = expanded ? FOLD : Math.min(100, sorted.length))}>
        {expanded ? t('список::Свернуть') : t('Показать все {n}', { n: sorted.length })}
      </button>
    {/if}
  </section>

  {#snippet releases(title: string, list: Album[])}
    <section>
      <h2>{title}</h2>
      <div class="grid" use:cascade>
        {#each list as al (al.ref)}
          <Tile title={al.title} subtitle={al.year ? String(al.year) : al.artist} image={al.cover_url} icon="disc" onclick={() => openRef(al.ref)} />
        {/each}
      </div>
    </section>
  {/snippet}
  {#if groups.albums.length}{@render releases(t('Альбомы'), groups.albums)}{/if}
  {#if groups.singles.length}{@render releases(t('Синглы и EP'), groups.singles)}{/if}

  {#if reposts.length}
    {@const repostCtx = `${context}:reposts`}
    {@const repostTitle = t('Репосты {name}', { name: a.name })}
    <section class="reposts">
      <div class="rh">
        <h2>{t('Репосты')}</h2>
        <span class="by" title={repostTitle}><Icon name="repeat" size={13} />{a.name}</span>
      </div>
      <div data-library-rows>
        {#each repostsShown as tr, i (tr.ref)}
          <TrackRow track={tr} onplay={() => player.playList(reposts, i, repostCtx, repostTitle)} />
        {/each}
      </div>
      {#if reposts.length > REPOSTS_FOLD}
        <button class="all" onclick={() => (repostsOpen = !repostsOpen)}>
          {repostsOpen ? t('список::Свернуть') : t('Показать все {n}', { n: reposts.length })}
        </button>
      {/if}
    </section>
  {/if}

  {#if similar.length}
    <section>
      <h2>{t('Похожие')}</h2>
      <div class="grid" use:cascade={similar.length}>
        {#each similar as s (s.ref)}
          <Tile
            title={s.name}
            subtitle={s.followers != null ? `${compact(s.followers)} ${tn(s.followers, ['подписчик', 'подписчика', 'подписчиков'])}` : t('Исполнитель')}
            image={s.avatar_url}
            icon="user"
            onclick={() => openRef(s.ref)}
          />
        {/each}
      </div>
    </section>
  {/if}
{/if}

<style>
  section {
    margin-top: 22px;
  }
  .h {
    display: flex;
    align-items: baseline;
    justify-content: space-between;
  }
  /* заголовки разделов — как полки Главной (20 / 700): главный на странице — имя исполнителя, а не каждый раздел */
  h2 {
    margin-bottom: var(--sp-3);
    font-size: calc(var(--fs-sub) * var(--fs, 1));
    font-weight: 700;
  }
  .count {
    margin-left: 10px;
    font-size: calc(var(--fs-2) * var(--fs, 1));
    font-weight: 600;
    color: var(--text-3);
    font-variant-numeric: tabular-nums;
  }
  .wait {
    font-size: calc(var(--fs-meta) * var(--fs, 1));
    color: var(--text-3);
    animation: wait-pulse 1.4s var(--ease) infinite alternate;
  }
  @keyframes wait-pulse {
    from {
      opacity: 0.45;
    }
  }
  /* сортировка: капсула переезжает к выбранной, стрелка поворачивается при смене направления */
  .sorts {
    position: relative;
    display: inline-flex;
    flex-wrap: wrap;
    gap: 2px;
    margin-bottom: var(--sp-3);
    padding: var(--sp-1);
    border-radius: 999px;
    background: var(--plate);
    border: 1px solid var(--card-line);
    box-shadow: var(--sheen);
  }
  .sort {
    position: relative;
    z-index: 1;
    display: inline-flex;
    align-items: center;
    gap: var(--sp-1);
    height: 28px;
    padding: 0 var(--sp-3);
    border-radius: 999px;
    color: var(--text-2);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
    font-weight: 600;
    transition:
      color var(--fast) var(--ease),
      transform var(--fast) var(--ease);
  }
  .sort:hover,
  .sort.on {
    color: var(--text);
  }
  .sort:active {
    transform: scale(0.96);
  }
  .sorts :global(.tab-ind.pill) {
    background: var(--hover);
  }
  .dir {
    display: inline-flex;
    margin-right: calc(-1 * var(--sp-1));
    color: var(--accent);
    transition: transform 0.35s cubic-bezier(0.32, 0.72, 0, 1);
    animation: dir-in 0.3s var(--ease);
  }
  .asc .dir {
    transform: rotate(180deg);
  }
  @keyframes dir-in {
    from {
      opacity: 0;
      scale: 0.6;
    }
  }
  @media (prefers-reduced-motion: reduce) {
    .dir,
    .wait {
      animation: none;
      transition: none;
    }
  }
  .more {
    height: 1px;
  }
  .all {
    display: block;
    margin: var(--sp-2) auto 0;
    padding: 6px 14px;
    border-radius: 999px;
    font-size: calc(var(--fs-meta) * var(--fs, 1));
    font-weight: 600;
    color: var(--text-2);
    transition:
      color var(--fast) var(--ease),
      background var(--fast) var(--ease);
  }
  .all:hover {
    color: var(--text);
    background: var(--hover);
  }
  .grid {
    display: grid;
    grid-template-columns: repeat(auto-fill, minmax(150px, 1fr));
    gap: 18px;
  }
  .grid :global(.tile) {
    width: auto;
  }
  .none {
    color: var(--text-3);
  }
  /* сервис не ответил — тихая строка над треками, без рамок и тревожного цвета */
  .saved {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: var(--sp-3);
    margin-top: var(--sp-4);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
    color: var(--text-3);
  }
  .relog {
    padding: 0;
    font: inherit;
    font-weight: 600;
    color: var(--text-2);
    transition: color var(--dur, 0.18s) var(--ease);
  }
  .relog:hover {
    color: var(--text);
  }
  /* «Репосты» и рядом значок репоста с ником исполнителя (как вкладка Reposts в SoundCloud) */
  .rh {
    display: flex;
    align-items: baseline;
    gap: var(--sp-3);
  }
  .by {
    display: inline-flex;
    align-items: center;
    gap: var(--sp-1);
    min-width: 0;
    font-size: calc(var(--fs-meta) * var(--fs, 1));
    font-weight: 600;
    color: var(--text-3);
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
    animation: by-in 0.4s var(--ease) 0.1s backwards;
  }
  .by :global(svg) {
    flex: none;
    align-self: center;
  }
  @keyframes by-in {
    from {
      opacity: 0;
      translate: -6px 0;
    }
  }
  @media (prefers-reduced-motion: reduce) {
    @keyframes by-in {
      from {
        opacity: 0;
      }
    }
  }
  .loading {
    display: flex;
    align-items: center;
    gap: 26px;
    padding: var(--sp-2) 0;
  }
  .sk {
    background: linear-gradient(90deg, var(--plate), var(--hover), var(--plate));
    background-size: 200% 100%;
    animation: shimmer 1.2s linear infinite;
  }
  .sk.round {
    width: 168px;
    height: 168px;
    border-radius: 50%;
  }
  .sk.line {
    width: 260px;
    height: 44px;
    border-radius: var(--radius-m);
  }
  @keyframes shimmer {
    to {
      background-position: -200% 0;
    }
  }
  .tint {
    position: absolute;
    inset: 0 0 auto;
    z-index: -1;
    height: 420px;
    background: linear-gradient(180deg, var(--artist-tint), transparent);
    opacity: 0;
    pointer-events: none;
    transition: opacity 0.8s var(--ease);
  }
  .tint.on {
    opacity: 1;
  }
  .svc {
    display: inline-flex;
    align-items: center;
    gap: 6px;
  }
</style>
