<script lang="ts">
  // Главная: Sonar Mix (обложка, заголовок, источник, плавающие
  // обложки следующих треков, большая кнопка); ниже по порядку — «Для тебя» (карточки подборок →
  // MixPage), «Релизы недели» тех, на кого стоят лайки, «Похоже на» трёх последних исполнителей;
  // потом тренды, плейлисты пользователей и чарты Sonar (с сервера, до него — заготовка).
  import { firstArtists } from '../lib/first-artists.svelte'
  import { untrack } from 'svelte'
  import Icon from '../components/Icon.svelte'
  import Tile from '../components/Tile.svelte'
  import Shelf from '../components/Shelf.svelte'
  import MixCard from '../components/MixCard.svelte'
  import { ShelfPixelHashes } from '../lib/pixel-collage.svelte'
  import { shelfCollages } from '../lib/shelf-covers'
  import RecapInvite from '../components/RecapInvite.svelte'
  import FriendsNow from '../components/FriendsNow.svelte'
  import PinShelf from '../components/PinShelf.svelte'
  import SonarCharts from '../components/SonarCharts.svelte'
  import Cover from '../components/Cover.svelte'
  import PlayPause from '../components/PlayPause.svelte'
  import { WAVE_FILTER_EMPTY, WAVE_PROVIDER_UNAVAILABLE, waveChoices } from '../lib/wave-controls'
  import WaveOptionsButton from './WaveOptionsButton.svelte'
  import type { Album } from '../lib/api'
  import { openRef, router } from '../app/router.svelte'
  import type { IconName } from '../components/icons'
  import type { MixId } from '../lib/home-mixes'
  import { mixes } from './mixes.svelte'
  import { player } from '../player/player.svelte'
  import { settings } from '../lib/settings.svelte'
  import { captureLibraryScope } from '../lib/library-scope'
  import { WAVE_MODES } from '../player/my-wave.svelte'
  import { wave } from '../player/my-wave.svelte'
  import { DAYPART_TEXT, daypart, home, releaseLabel, weekReleases } from './home-data.svelte'
  import { cascade } from '../lib/cascade'
  import { t } from '../lib/i18n.svelte'
  import SonarField from '../components/SonarField.svelte'
  import { watchLocalHour } from '../lib/home-clock'
  import ContinueListening from './ContinueListening.svelte'
  import HomeRecent from './HomeRecent.svelte'
  import { offline } from '../lib/offline.svelte'
  import IconButton from '../components/IconButton.svelte'
  import { homeLayout } from '../lib/home-sections'
  import HomeSections from './HomeSections.svelte'
  import WaveOverview from './WaveOverview.svelte'
  import { isRoomContext } from '../lib/rooms/room-context'
  import OfflineHome from './OfflineHome.svelte'

  const wavePage = $derived(router.page === 'home' && router.param === 'wave')
  const inRoom = $derived(isRoomContext(player.context))
  let editingSections = $state(false)
  const layout = $derived(homeLayout(settings.get('home.sections')))
  const visibleSections = $derived(layout.order.filter(key => !layout.hidden.includes(key)))
  const section = { pins:pinsBlock, friends:friendsBlock, mixes:mixesBlock, recap:recapBlock,
    releases:releasesBlock, similar:similarBlock, recent:recentBlock, charts:chartsBlock }

  let listen = $state<HTMLButtonElement>()
  let clock = $state(new Date())
  const hour = $derived(clock.getHours())
  const hello = $derived(DAYPART_TEXT[daypart(hour)].hello)
  $effect(() => {
    if (router.page !== 'home' || offline.on) return
    return watchLocalHour(() => untrack(() => {
      const now = new Date()
      if (clock.toDateString() !== now.toDateString()) void home.loadReleases()
      clock = now
    }))
  })
  const name = $derived(settings.get('profile.name')?.trim() || home.account?.name?.trim() || '')

  const releases = $derived(weekReleases(home.releases, clock.getTime()))

  /** Значок пустой мозаики подборки. */
  const MIX_ICON: Record<MixId, IconName> = { capsule: 'sparkles', daypart: 'clock', recent: 'history', new: 'disc', fresh: 'trending', like: 'music' }
  // какие подборки показывать: пустые сетевые — пока грузятся, «Похоже на трек» — всегда, когда есть история
  const forYou = $derived(
    (['capsule', 'daypart', 'new', 'fresh', 'like'] as const).filter((id) =>
      id === 'like' ? !!(mixes.seed || home.recent.length) : mixes.tracks(id).length > 0 || mixes.isLoading(id),
    ),
  )

  const shelfTracks = $derived(forYou.map(id => mixes.tracks(id)))
  const shelfHashes = new ShelfPixelHashes()
  const shelfArt = $derived(shelfCollages(shelfTracks, url => shelfHashes.hashes[url] ?? null))
  $effect(() => {
    if (router.page !== 'home' || offline.on) return
    shelfHashes.set(shelfTracks)
    return () => shelfHashes.cancel()
  })

  // Новая библиотека могла открыться, пока Главная оставалась на экране.
  // Не подписываемся на флаги ожидания самих запросов.
  $effect(() => {
    home.revision
    if (offline.on || !settings.loaded) return
    // Повторить чтение после подтверждения области, даже если экран уже открыт.
    settings.verifiedProfileStamp()
    untrack(() => { if (!wave.active) void wave.prefetch() })
    if (wavePage) return
    const current = captureLibraryScope()
    let mounted = true
    untrack(() => {
      void home.load().then(ready => {
        if (ready && mounted && current() && !offline.on) void mixes.load()
      })
      wave.ensureCovers()
    })
    return () => { mounted = false }
  })

  const filterCaption = $derived.by(() => {
    const lang = settings.get('wave.track_language'), rap = settings.get('wave.genre') === 'rap'
    if (wave.mode !== 'own') return ''
    if (lang === 'en') return t(rap ? 'Рэп на английском' : 'Английский')
    if (lang === 'ru') return t(rap ? 'Рэп на русском' : 'Русский')
    return rap ? t('Рэп и хип-хоп') : ''
  })
  $effect(() => {
    firstArtists.selected
    if (!offline.on && settings.loaded) untrack(() => void home.loadSimilar())
  })

  const playingWave = $derived(wave.active && player.playing)
  const waveNotice = $derived.by(() => {
    if (wave.shortage === 'provider') return { text: t(WAVE_PROVIDER_UNAVAILABLE), action: 'retry' } as const
    const picked = waveChoices(settings.get('wave.discovery'), settings.get('wave.track_language'), settings.get('wave.genre'))
    const filtered = !!wave.source || picked.track_language !== 'any' || picked.genre !== 'any'
    if (wave.shortage === 'matches' || (filtered && wave.error === t(WAVE_FILTER_EMPTY))) {
      return { text: wave.source ? t('Мало совпадений. Попробуй другой сервис или сбрось фильтры') : t(WAVE_FILTER_EMPTY), action: filtered ? 'reset' : null } as const
    }
    if (wave.discoveryShort) return {
      text: t('Новых исполнителей меньше, чем выбрано. Добавь другие источники или расширь фильтры.'),
      action: filtered ? 'reset' : null,
    } as const
    return null
  })
  function retryWave() {
    listen?.focus({ preventScroll: true })
    void wave.retryShortage()
  }
  function resetWaveFilters() {
    // Кнопка исчезает после сброса — оставить фокус в том же месте Главной, а не в body.
    listen?.focus({ preventScroll: true })
    settings.set('wave.track_language', 'any')
    settings.set('wave.genre', 'any')
    wave.setSource(null)
  }

  function playSimilar(i: number) {
    void player.playList(home.similar, i, 'similar', t('Похоже на'))
  }
  function openAlbum(a: Album) {
    openRef(a.ref)
  }

  const mode = $derived(WAVE_MODES.find((m) => m.id === wave.mode) ?? WAVE_MODES[0])

</script>

{#snippet pinsBlock()}
<PinShelf withHandoff onRestoreFocus={() => listen?.focus({ preventScroll: true })} />
{/snippet}

{#snippet friendsBlock()}
<FriendsNow />
{/snippet}

{#snippet mixesBlock()}
<!-- «Для тебя»: подборки-карточки; клик открывает страницу подборки (MixPage), а не очередь -->
<!-- «Для тебя» — главное на странице (PC_POLISH 2.1): заголовок крупнее остальных, карточки шире релизов -->
<section class="block lead">
  <h2>{t('Для тебя')}</h2>
  {#if forYou.length}
    <Shelf wheel trapWheel key={forYou.length}>
      {#each forYou as id, i (id)}
        <MixCard
          title={mixes.title(id)}
          tracks={shelfTracks[i]}
          covers={shelfArt[i]}
          loading={mixes.isLoading(id)}
          hint={id === 'like' ? t('Выбери трек, соберу похожее') : t('Пока пусто. Слушай и лайкай')}
          icon={MIX_ICON[id]}
          onclick={() => router.go('mix', id)}
        />
      {/each}
    </Shelf>
  {:else if home.loading}
    {@render skeleton()}
  {:else}
    <p class="empty">{t('Послушай что-нибудь, и здесь соберётся подборка под утро, день, вечер и ночь.')}</p>
  {/if}
</section>
{/snippet}

{#snippet recapBlock()}
<RecapInvite />
{/snippet}

{#snippet releasesBlock()}
<section class="block">
  <h2>{t('Свежие релизы')}</h2>
  {#if releases.length}
    <Shelf wheel>
      {#each releases as a (a.ref)}
        <Tile title={a.title} subtitle={a.artist} meta={releaseLabel(a.released, clock)} image={a.cover_url} icon="disc" source={a.ref} onclick={() => openAlbum(a)} />
      {/each}
    </Shelf>
  {:else if home.releasesLoading}
    {@render skeleton()}
  {:else}
    <p class="empty">{t('Лайкай треки и исполнителей, и здесь появятся их новые релизы за неделю.')}</p>
  {/if}
</section>
{/snippet}

{#snippet similarBlock()}
<!-- «Похоже на» трёх последних исполнителей: аватар и имя открывают исполнителя -->
{#if home.similar.length || home.similarLoading}
  <section class="block">
    <div class="like-head">
      <h2>{t('Похоже на')}</h2>
      {#if home.similarArtists.length}
        <div class="seeds" use:cascade={home.similarArtists.map((a) => a.name).join('|')}>
          {#each home.similarArtists as a (a.ref || a.name)}
            <button class="seed press" disabled={!a.ref} title={a.ref ? t('Открыть исполнителя') : a.name} onclick={() => openRef(a.ref)}>
              {#if a.avatar_url}<img src={offline.src(a.avatar_url)} alt="" />{:else}<span class="seed-ph">{a.name.slice(0, 1).toUpperCase()}</span>{/if}
              <span class="seed-name">{a.name}</span>
            </button>
          {/each}
        </div>
      {/if}
    </div>
    {#if home.similar.length}
      <Shelf wheel key={home.similar.length}>
        {#each home.similar as t, i (t.ref)}
          <Tile title={t.title} subtitle={t.artist} image={t.cover_url} source={t.ref} onclick={() => playSimilar(i)} />
        {/each}
      </Shelf>
    {:else}
      {@render skeleton()}
    {/if}
  </section>
{/if}
{/snippet}

{#snippet recentBlock()}
<HomeRecent tracks={mixes.tracks('recent')} />
{/snippet}

{#snippet chartsBlock()}
<!-- Чарты по колонкам «Треки · Плейлисты · Исполнители · Альбомы» (`GET /charts` + `/community/playlists`, API.md §5а);
     без входа и в офлайне блока нет. «Продолжить с …» — `HomeServer` выше. Полок-заглушек «Скоро» нет (PC_POLISH 2.2б). -->
<SonarCharts home />
{/snippet}

{#if offline.on}
  {#if visibleSections.includes('recent')}<ContinueListening />{/if}
  <OfflineHome />
{:else}
<section class="hero" class:standalone={wavePage} data-sonar-home class:on={wave.active}>
  <div class="hero-text">
    <h1 class="font-wave" data-fx-title>{#if wavePage}{t('Sonar Mix')}{:else}{t(hello)}{#if name}, <em>{name}</em>{/if}{/if}</h1>
    <div class="mix-entry">
      {#if wavePage}
        <span class="kind">{filterCaption || t(mode.title)}{#if wave.active && wave.seed} · {t('в стиле «{title}»', { title: wave.seed.title })}{/if}</span>
      {:else}
        <button class="kind enter" aria-label={t('Sonar Mix')} onclick={() => router.go('home', 'wave')}>
          <strong class="font-wave">{t('Sonar Mix')}</strong>
          <Icon name="chevronRight" size={18} />
        </button>
        <span class="kind">{filterCaption || t(mode.title)}{#if wave.active && wave.seed} · {t('в стиле «{title}»', { title: wave.seed.title })}{/if}</span>
      {/if}
      <div class="actions" data-onboard-tip="mix">
        {#if wavePage && inRoom}
          <button class="listen press" onclick={() => router.go('social', 'room')}>{t('Комната')}</button>
        {:else}
          <button
            class="listen press"
            class:busy={wave.loading && !wave.active}
            bind:this={listen}
            title={wave.error && !wave.active && !waveNotice ? wave.error : undefined}
            onclick={() => wave.toggle()}
          >
            <PlayPause playing={playingWave} size={18} />
            {playingWave ? t('Пауза') : t('Слушать')}
          </button>
          <WaveOptionsButton />
        {/if}
        {#if wavePage}
          <IconButton icon="refresh" label={t('Обновить подборку')} disabled={wave.loading}
            onclick={() => wave.active ? wave.more() : wave.prefetch(true)} />
        {:else}
          <IconButton icon="sort" label={t('Разделы Главной')} onclick={() => editingSections = true} />
        {/if}
      </div>
      {#if waveNotice}
        <div class="filter-notice">
          <span role="status">{waveNotice.text}</span>
          {#if waveNotice.action === 'reset'}
            <button type="button" class="reset-filters" onclick={resetWaveFilters}>{t('Сбросить фильтры')}</button>
          {:else if waveNotice.action === 'retry'}
            <button type="button" class="reset-filters" disabled={wave.loading} onclick={retryWave}>{t('Повторить')}</button>
          {/if}
        </div>
      {/if}
    </div>
  </div>
  <div class="hero-field"><SonarField playing={player.playing} /></div>
</section>

<WaveOverview compact={!wavePage} />
{#if !wavePage}
  {#if visibleSections.includes('recent')}<ContinueListening />{/if}
  {#each visibleSections as id (id)}
    {@render section[id]()}
  {/each}
  {#if editingSections}
    <HomeSections onclose={() => editingSections = false} />
  {/if}
{/if}
{/if}

{#snippet skeleton()}
  <div class="row" aria-label={t('Загрузка…')}>
    {#each { length: 7 } as _, i (i)}
      <div class="sk-tile"><div class="sk-cover skel"></div><div class="sk-line skel"></div><div class="sk-line short skel"></div></div>
    {/each}
  </div>
{/snippet}

<style>
  .hero {
    --greeting-size: clamp(40px, 5.6vw, 68px);
    position: relative;
    display: grid;
    grid-template-columns: minmax(0, 1.2fr) minmax(0, 1fr);
    align-items: start;
    gap: var(--sp-4);
    padding: var(--sp-4) 0 var(--sp-5);
  }
  .hero-text {
    position: relative;
    z-index: 1;
    /* герой не вылезает из своей колонки: размер заголовка ограничен её шириной (--hero-fit),
       самое длинное слово фраз (~10 букв широким шрифтом, ~9em) влезает при 11cqi */
    container: home-greeting / inline-size;
    --hero-fit: 11cqi;
    min-width: 0;
    display: flex;
    flex-direction: column;
    align-items: flex-start;
  }
  .hero h1 {
    margin: 0;
    max-width: 100%;
    font-size: min(var(--greeting-size), var(--hero-fit));
    min-block-size: calc(var(--greeting-size) * 0.98);
    overflow-wrap: anywhere;
    line-height: 0.98;
    letter-spacing: -0.02em;
    animation: rise-in calc(var(--normal) * 1.6) var(--ease) both;
  }
  /* При открытии очереди шрифт может стать меньше, но закрепы не должны подскакивать. */
  .hero h1:has(em) {
    min-block-size: calc(var(--greeting-size) * 1.96);
  }
  @container home-greeting (width < 360px) {
    .hero h1, .hero h1:has(em) { min-block-size: 0; }
  }
  .hero h1 em {
    display: block;
    font-style: normal;
    color: var(--accent-word);
    transition: color 0.6s var(--ease);
  }
  .mix-entry {
    display: grid;
    gap: var(--sp-3);
    margin-top: var(--sp-5);
    animation: rise-in var(--normal) var(--ease) 60ms backwards;
    max-width: 100%;
  }
  .enter strong { font-size: min(8cqi, 42px); letter-spacing:-.03em; line-height:1.1 }
  .kind.enter {
    color:var(--text);
    display: inline-flex;
    align-items: center;
    gap: var(--sp-1);
    min-height: 28px;
    margin-block: -5px;
    text-align: left;
    justify-self: start;
  }
  .enter:hover, .enter:focus-visible { color: var(--text); }
  .hero.standalone { padding-block: var(--sp-2); }
  .standalone .hero-field { height: clamp(140px, 23vh, 226px); }
  .kind {
    color: var(--text-3);
    font-size: calc(15px * var(--fs, 1));
  }
  .filter-notice {
    display: flex;
    flex-wrap: wrap;
    align-items: baseline;
    gap: var(--sp-1) var(--sp-2);
    min-width: 0;
    color: var(--text-2);
    font-size: calc(var(--fs-2) * var(--fs, 1));
    overflow-wrap: anywhere;
  }
  .reset-filters {
    padding: 2px 0;
    color: var(--text);
    text-align: left;
    text-decoration: underline;
    text-underline-offset: .17em;
  }
  .reset-filters:hover { text-decoration-thickness: 2px; }
  @keyframes rise-in {
    from {
      opacity: 0;
      transform: translateY(8px);
    }
  }
  .actions {
    position: relative;
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: var(--sp-2);
  }
  .listen {
    display: inline-flex;
    align-items: center;
    gap: 8px;
    height: 46px;
    padding: 0 22px 0 18px;
    border-radius: 999px;
    background: var(--text);
    color: var(--on-text); /* solid ink, independent of window transparency */
    font-weight: 700;
    transition:
      transform var(--fast) var(--ease),
      filter var(--fast) var(--ease),
      opacity var(--normal) var(--ease);
  }
  .listen:hover {
    filter: brightness(0.92);
  }
  .listen:active {
    transform: scale(0.96);
  }
  .listen.busy {
    opacity: 0.5;
    pointer-events: none;
  }
  .hero-field {
    background:radial-gradient(ellipse, color-mix(in srgb, var(--accent) 10%, transparent), transparent 70%);
    animation: rise-in 420ms var(--ease) backwards;
    position: relative;
    align-self: center;
    height: clamp(170px, 20vw, 226px);
    opacity: 0.9;
  }
  @media (max-width: 760px) {
    .hero {
      grid-template-columns: minmax(0, 3fr) minmax(0, 2fr);
      gap: var(--sp-2);
    }
  }
  @media (prefers-reduced-motion: reduce) {
    .hero h1 {
      animation: none;
    }
  }
  .block {
    margin-top: var(--section-gap);
  }
  /* заголовки полок — 20 / 700, главный («Для тебя») — 24 / 800: раньше все были одинаково жирными */
  h2 {
    display: flex;
    align-items: center;
    gap: var(--sp-2);
    font-size: calc(var(--fs-sub) * var(--fs, 1));
    font-weight: 700;
    margin-bottom: var(--head-gap);
  }
  .lead {
    margin-top: var(--sp-6);
  }
  .lead h2 {
    font-size: calc(var(--fs-h2) * var(--fs, 1));
    font-weight: 800;
  }
  .lead :global(.mix) {
    --card-w: calc(var(--card-w-base, 176px) * 1.25);
  }
  .row {
    display: flex;
    gap: var(--sp-4);
    overflow-x: auto;
    overflow-y: hidden;
    padding-bottom: 4px;
    scrollbar-width: none;
  }
  .row::-webkit-scrollbar {
    display: none;
  }
  .empty {
    margin: 0;
    color: var(--text-3);
  }
  .sk-tile {
    display: flex;
    flex-direction: column;
    gap: var(--sp-2);
    width: var(--card-w);
    flex-shrink: 0;
  }
  .sk-cover {
    aspect-ratio: 1;
    border-radius: var(--radius-l);
  }
  .sk-line {
    height: 12px;
    width: 80%;
    border-radius: 6px;
  }
  .sk-line.short {
    width: 50%;
  }
  /* «Похоже на»: чипы исполнителей — своей строкой под заголовком, а не впритык к нему */
  .like-head {
    display: flex;
    flex-direction: column;
    align-items: flex-start;
    gap: var(--sp-3);
    margin-bottom: var(--head-gap);
  }
  .like-head h2 {
    margin-bottom: 0;
  }
  .seeds {
    display: flex;
    flex-wrap: wrap;
    gap: var(--sp-2);
  }
  .seed {
    display: inline-flex;
    align-items: center;
    gap: 8px;
    max-width: 220px;
    height: 34px;
    padding: 0 12px 0 4px;
    border-radius: 999px;
    background: var(--plate);
    border: 1px solid var(--card-line);
    color: var(--text-2);
    font-weight: 600;
    transition:
      background var(--fast) var(--ease),
      color var(--fast) var(--ease),
      transform var(--fast) var(--ease);
  }
  .seed:not(:disabled):hover {
    background: var(--hover);
    color: var(--text);
  }
  .seed:not(:disabled):active {
    transform: scale(0.96);
  }
  .seed:disabled {
    cursor: default;
  }
  .seed img,
  .seed-ph {
    flex: none;
    width: 26px;
    height: 26px;
    border-radius: 50%;
    object-fit: cover;
  }
  .seed-ph {
    display: grid;
    place-items: center;
    background: var(--hover);
    color: var(--text-2);
    font-size: calc(12px * var(--fs, 1));
  }
  .seed-name {
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
</style>
