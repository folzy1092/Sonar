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
  import RecapInvite from '../components/RecapInvite.svelte'
  import FriendsNow from '../components/FriendsNow.svelte'
  import PinShelf from '../components/PinShelf.svelte'
  import { isTopStyle } from '../app/top-nav'
  import HomeServer from '../components/HomeServer.svelte'
  import SonarCharts from '../components/SonarCharts.svelte'
  import Cover from '../components/Cover.svelte'
  import PlayPause from '../components/PlayPause.svelte'
  import WaveOptionsButton from './WaveOptionsButton.svelte'
  import type { Album } from '../lib/api'
  import { openRef, router } from '../app/router.svelte'
  import type { IconName } from '../components/icons'
  import type { MixId } from '../lib/home-mixes'
  import { mixes } from './mixes.svelte'
  import { player } from '../player/player.svelte'
  import { settings } from '../lib/settings.svelte'
  import { WAVE_MODES } from '../player/my-wave.svelte'
  import { reducedMotion } from '../lib/motion'
  import { cubicOut } from 'svelte/easing'
  import { pins } from '../lib/pins.svelte'
  import { wave } from '../player/my-wave.svelte'
  import { DAYPART_TEXT, daypart, home, releaseLabel, weekReleases } from './home-data.svelte'
  import { cascade } from '../lib/cascade'
  import { t } from '../lib/i18n.svelte'
  import SonarField from '../components/SonarField.svelte'
  import { watchLocalHour } from '../lib/home-clock'
  import HomeRecent from './HomeRecent.svelte'
  import { offline } from '../lib/offline.svelte'
  import OfflineHome from './OfflineHome.svelte'

  let hour = $state(new Date().getHours())
  const hello = $derived(DAYPART_TEXT[daypart(hour)].hello)
  $effect(() => {
    if (router.page === 'home' && !offline.on) return watchLocalHour(value => { hour = value })
  })
  let moodsOpen = $state(false)
  let optionsOpen = $state(false)

  /** Клик мимо всплывашки настроений — закрыть (открывается и закрывается только кликом). */
  function outside(node: HTMLElement, close: () => void) {
    const onDown = (e: MouseEvent) => {
      const target = e.target as Node
      if (!node.contains(target) && !(target instanceof Element && target.closest('.moods-btn'))) close()
    }
    window.addEventListener('mousedown', onDown, true)
    return { destroy: () => window.removeEventListener('mousedown', onDown, true) }
  }

  function pop(_n: Element) {
    if (reducedMotion()) return { duration: 140, css: (t: number) => `opacity:${t}` }
    return { duration: 200, easing: cubicOut, css: (t: number, u: number) => `opacity:${t};transform:translateY(${-6 * u}px) scale(${0.97 + 0.03 * t})` }
  }
  const name = $derived(settings.get('profile.name')?.trim() || home.account?.name?.trim() || '')

  // За последнюю неделю пусто — берём самые свежие доступные релизы.
  const week = $derived(weekReleases(home.releases))
  const releases = $derived(week.length ? week : home.releases)

  /** Значок пустой мозаики подборки. */
  const MIX_ICON: Record<MixId, IconName> = { capsule: 'sparkles', daypart: 'clock', recent: 'history', new: 'disc', fresh: 'trending', like: 'music' }
  // какие подборки показывать: пустые сетевые — пока грузятся, «Похоже на трек» — всегда, когда есть история
  const forYou = $derived(
    (['capsule', 'daypart', 'new', 'fresh', 'like'] as const).filter((id) =>
      id === 'like' ? !!(mixes.seed || home.recent.length) : mixes.tracks(id).length > 0 || mixes.isLoading(id),
    ),
  )

  // в офлайне сеть не трогаем; режим выключили, пока Главная открыта, — догружаем
  // зависим только от офлайна: load() и ensureCovers() читают своё состояние (loading, covers), и без
  // untrack неудачная загрузка (нет сервисов, нет сети) перезапускала эффект по кругу — главный поток вставал
  $effect(() => {
    if (offline.on) return
    untrack(() => {
      void home.load().then(() => mixes.load())
      wave.ensureCovers()
    })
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
    if (!offline.on) untrack(() => void home.loadSimilar())
  })

  const playingWave = $derived(wave.active && player.playing)

  function playSimilar(i: number) {
    void player.playList(home.similar, i, 'similar', t('Похоже на'))
  }
  function openAlbum(a: Album) {
    openRef(a.ref)
  }

  const mode = $derived(WAVE_MODES.find((m) => m.id === wave.mode) ?? WAVE_MODES[0])

</script>

{#if offline.on}
  <OfflineHome />
{:else}
<section class="hero" class:on={wave.active}>
  <div class="hero-text">
    <h1 class="font-wave" data-fx-title>{t(hello)}{#if name}, <em>{name}</em>{/if}</h1>
    <span class="kind">
      {filterCaption ? t('Sonar Mix · {mode}', { mode: filterCaption }) : mode.id === 'own' ? t('Sonar Mix · По твоему вкусу') : t('Sonar Mix · {mode}', { mode: t(mode.title) })}{#if wave.loading} · {t('подбираю…')}{:else if wave.active && wave.seed} · {t('в стиле «{title}»', { title: wave.seed.title })}{/if}
    </span>
    <div class="actions" data-onboard-tip="mix">
      <button
        class="listen press"
        class:busy={wave.loading && !wave.active}
        title={wave.error && !wave.active ? wave.error : undefined}
        onclick={() => wave.toggle()}
      >
        <PlayPause playing={playingWave} size={18} />
        {playingWave ? t('Пауза') : t('Слушать')}
      </button>
      <button
        class="moods-btn press"
        class:on={moodsOpen}
        aria-label={t('Настроение Sonar Mix')}
        title={t('Настроение Sonar Mix')}
        aria-expanded={moodsOpen}
        onclick={() => { optionsOpen = false; moodsOpen = !moodsOpen }}
      >
        <Icon name="adjustments" size={18} />
      </button>
      <WaveOptionsButton bind:open={optionsOpen} onOpen={() => (moodsOpen = false)} />
      {#if moodsOpen}
        <div class="moods" role="dialog" aria-label={t('Настроение Sonar Mix')} use:outside={() => (moodsOpen = false)} transition:pop>
          <b>{t('Какое настроение?')}</b>
          <div class="chips">
            {#each WAVE_MODES as m (m.id)}
              <button class="chip press" class:on={wave.mode === m.id} title={t(m.sub)} onclick={() => void wave.setMode(m.id, wave.active)}>
                <Icon name={m.icon} size={15} />{t(m.title)}
              </button>
            {/each}
          </div>
          <button class="pin-wave press" onclick={() => pins.toggle({ ref: 'wave', title: '', cover: null })}>
            <Icon name="pin" size={15} filled={pins.has('wave')} />
            {pins.has('wave') ? t('Открепить от панели') : t('Закрепить Sonar Mix в панели')}
          </button>
        </div>
      {/if}
    </div>
  </div>
  <div class="hero-field"><SonarField playing={playingWave} /></div>
</section>

<!-- «Для тебя»: подборки-карточки; клик открывает страницу подборки (MixPage), а не очередь -->
<!-- «Для тебя» — главное на странице (PC_POLISH 2.1): заголовок крупнее остальных, карточки шире релизов -->
<section class="block lead">
  <h2>{t('Для тебя')}</h2>
  {#if forYou.length}
    <Shelf wheel key={forYou.length}>
      {#each forYou as id (id)}
        <MixCard
          title={mixes.title(id)}
          tracks={mixes.tracks(id)}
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

<div class="compact-rows">
  {#if isTopStyle(settings.get('tabs.style'))}<PinShelf />{/if}
  <HomeServer />
  <FriendsNow />
</div>
<RecapInvite />

<section class="block">
  <h2>{t('Свежие релизы')}</h2>
  {#if releases.length}
    <Shelf wheel>
      {#each releases as a (a.ref)}
        <Tile title={a.title} subtitle={a.artist} meta={releaseLabel(a.released) ?? (a.year ? String(a.year) : undefined)} image={a.cover_url} icon="disc" source={a.ref} onclick={() => openAlbum(a)} />
      {/each}
    </Shelf>
  {:else if home.releasesLoading}
    {@render skeleton()}
  {:else}
    <p class="empty">{t('Лайкай треки и исполнителей, и здесь появятся их новые релизы за неделю.')}</p>
  {/if}
</section>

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
      <Shelf key={home.similar.length}>
        {#each home.similar as t, i (t.ref)}
          <Tile title={t.title} subtitle={t.artist} image={t.cover_url} source={t.ref} onclick={() => playSimilar(i)} />
        {/each}
      </Shelf>
    {:else}
      {@render skeleton()}
    {/if}
  </section>
{/if}

<HomeRecent tracks={mixes.tracks('recent')} />

<!-- Чарты по колонкам «Треки · Плейлисты · Исполнители · Альбомы» (`GET /charts` + `/community/playlists`, API.md §5а);
     без входа и в офлайне блока нет. «Продолжить с …» — `HomeServer` выше. Полок-заглушек «Скоро» нет (PC_POLISH 2.2б). -->
<SonarCharts home />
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
    position: relative;
    display: grid;
    grid-template-columns: minmax(0, 1.2fr) minmax(0, 1fr);
    align-items: center;
    gap: 16px;
    min-height: 300px;
    padding: 8px 0 0;
  }
  .hero-text {
    position: relative;
    z-index: 1;
    /* герой не вылезает из своей колонки: размер заголовка ограничен её шириной (--hero-fit),
       самое длинное слово фраз (~10 букв широким шрифтом, ~9em) влезает при 11cqi */
    container-type: inline-size;
    --hero-fit: 11cqi;
    min-width: 0;
    display: flex;
    flex-direction: column;
    align-items: flex-start;
    gap: 10px;
  }
  .hero h1 {
    margin: 0;
    max-width: 100%;
    font-size: min(clamp(40px, 5.6vw, 76px), var(--hero-fit));
    overflow-wrap: anywhere;
    line-height: 0.98;
    letter-spacing: -0.02em;
    animation: rise-in calc(var(--normal) * 1.6) var(--ease) both;
  }
  .hero h1 em {
    font-style: normal;
    color: var(--accent-word);
    transition: color 0.6s var(--ease);
  }
  .kind {
    color: var(--text-3);
    font-size: calc(13px * var(--fs, 1));
  }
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
    gap: 10px;
    margin-top: 12px;
  }
  .listen {
    display: inline-flex;
    align-items: center;
    gap: 8px;
    height: 46px;
    padding: 0 22px 0 18px;
    border-radius: 999px;
    background: var(--text);
    color: var(--surface-0);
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
  .moods-btn {
    display: grid;
    place-items: center;
    width: 46px;
    height: 46px;
    border-radius: 50%;
    background: var(--plate);
    border: 1px solid var(--card-line);
    color: var(--text-2);
    transition:
      background var(--fast) var(--ease),
      color var(--fast) var(--ease);
  }
  .moods-btn:hover,
  .moods-btn.on {
    background: var(--hover);
    color: var(--text);
  }
  .moods {
    position: absolute;
    top: calc(100% + 10px);
    left: 0;
    z-index: 5;
    display: flex;
    flex-direction: column;
    gap: 10px;
    width: min(380px, 80vw);
    padding: 14px;
    border-radius: 18px;
    background: var(--surface-1, var(--surface-0));
    border: 1px solid var(--card-line);
    box-shadow: 0 18px 50px rgba(0, 0, 0, 0.45);
  }
  .moods b {
    font-size: calc(13px * var(--fs, 1));
  }
  .pin-wave {
    display: inline-flex;
    align-items: center;
    gap: var(--sp-2);
    align-self: flex-start;
    height: var(--ctl-s);
    padding: 0 var(--sp-3);
    margin-left: calc(-1 * var(--sp-3));
    border-radius: 999px;
    color: var(--text-2);
    font-size: calc(13px * var(--fs, 1));
    transition:
      background var(--fast) var(--ease),
      color var(--fast) var(--ease);
  }
  .pin-wave:hover {
    background: var(--hover);
    color: var(--text);
  }
  .chips {
    display: flex;
    flex-wrap: wrap;
    gap: 6px;
  }
  .chip {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    height: 32px;
    padding: 0 12px;
    border-radius: 999px;
    background: var(--plate);
    color: var(--text-2);
    font-size: calc(13px * var(--fs, 1));
    transition:
      background var(--fast) var(--ease),
      color var(--fast) var(--ease);
  }
  .chip:hover {
    background: var(--hover);
    color: var(--text);
  }
  .chip.on {
    background: var(--text);
    color: var(--surface-0);
    font-weight: 600;
  }
  .hero-field {
    position: relative;
    height: 300px;
    opacity: 0.9;
  }
  @media (max-width: 760px) {
    .hero {
      grid-template-columns: minmax(0, 3fr) minmax(0, 2fr);
      gap: var(--sp-2);
    }
    .hero-field {
      height: 190px;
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
  .compact-rows {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(min(100%, 340px), 1fr));
    gap: var(--sp-4);
    align-items: start;
  }
  .compact-rows:has(> :global(*)) { margin-top: var(--section-gap); }
  .compact-rows > :global(*) { margin-top: 0; min-width: 0; }
  .compact-rows:has(> :global(.resume)) > :global(.friends-now) { grid-column: 1 / -1; }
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
