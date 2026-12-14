<script lang="ts">
  import { repeatIcon, repeatLabel, shuffleLabel } from '../player/repeat-ui'
  // Страница «Сейчас играет» обложка слева, справа название
  // по центру, ползунок на всю ширину, волна по звуку, блок кнопок, строка громкости; ниже — очередь.
  import Icon from '../components/Icon.svelte'
  import PlayPause from '../components/PlayPause.svelte'
  import { pulse } from '../lib/pulse'
  import { glide, rise, xfade, slide } from '../lib/motion'
  import { growLimit, QUEUE_WINDOW, queueItems, queueView } from '../player/queue-view'
  import { isPartyContext, partyBase } from '../player/blend/party-core'
  import { nearEnd } from '../lib/near-end'
  import { replay } from '../lib/replay'
  import { WAVE_CONTEXT, wave } from '../player/my-wave.svelte'
  import { settings } from '../lib/settings.svelte'
  import IconButton from '../components/IconButton.svelte'
  import Cover from '../components/Cover.svelte'
  import LoadFx from '../components/LoadFx.svelte'
  import NextUp from '../components/NextUp.svelte'
  import TrackRow from '../components/TrackRow.svelte'
  import Switch from '../components/settings/Switch.svelte'
  import { autoplay } from '../player/autoplay.svelte'
  import SeekBar from '../player/SeekBar.svelte'
  import BlendButton from '../player/BlendButton.svelte'
  import SpeedButton from '../player/SpeedButton.svelte'
  import OwnSoundChip from '../player/OwnSoundChip.svelte'
  import SleepButton from '../player/SleepButton.svelte'
  import { sleep } from '../player/sleep.svelte'
  import EqButton from '../player/EqButton.svelte'
  import { mini } from '../lib/mini.svelte'
  import Wave from '../player/Wave.svelte'
  import WhyLine from '../player/WhyLine.svelte'
  import { formatTime, player } from '../player/player.svelte'
  import { playsFromLabel, qualityLabel } from '../lib/fallback'
  import { library } from '../lib/library.svelte'
  import { trackMenu } from '../lib/menu.svelte'
  import { hasSelection } from '../lib/selection'
  import { openRef } from '../app/router.svelte'
  import { lyrics } from '../lyrics/lyrics.svelte'
  import { t } from '../lib/i18n.svelte'
  import { offline } from '../lib/offline.svelte'

  const track = $derived(player.current)
  /** Кнопка скорости — плашка «Свой звук» открывает её всплывашку. */
  let speed: SpeedButton | undefined = $state()
  /** Пока тянут ползунок при визуализаторе «На ползунке» — куда (мс); метка идёт за пальцем. */
  let scrubMs = $state<number | null>(null)
  // стиль страницы (Плеер → Вид): обычный — обложка 320 px; большой — на всю колонку; пластинка —
  // круглая наклейка на виниле (≈ 62 % диска)
  const pstyle = $derived(settings.get('player.style'))
  /** Ширина блока «обложка + колонка» — обложка не шире 48 % (узкое окно). */
  let topW = $state(0)
  /** Высота правой колонки вместе с верхним отступом — обложка квадратная вровень с ней. */
  let sideH = $state(0)
  /** Верхний отступ колонки (`.side` padding-top): обложка начинается вровень с названием. */
  const SIDE_TOP = 30
  const queueSide = $derived(settings.get('queue.show') && settings.get('queue.position') !== 'bottom')
  const coverMax = $derived(queueSide ? 280 : topW ? Math.floor(topW * 0.48) : 320)
  const coverSize = $derived(sideH ? Math.max(200, Math.min(sideH - SIDE_TOP, Math.max(200, coverMax))) : 320)
  // очередь: «Ранее» (последние сыгранные), «Сейчас играет», «Далее» как в SoundCloud — своя очередь,
  // ниже тумблер «Авто похожие» и похожие автоплея. Ключ строки — стабильный id элемента очереди:
  // при «вперёд / назад» строки переезжают (animate:glide), а не появляются заново
  const queue = $derived(
    queueView({ tracks: player.tracks, order: player.order, pos: player.pos, ids: player.entryIds, autoRefs: player.autoRefs }),
  )
  // окно очереди: сразу — {QUEUE_WINDOW} треков после текущего, дальше догружаются при прокрутке (nearEnd);
  // новая очередь (другой источник) — окно снова маленькое
  let limit = $state(QUEUE_WINDOW)
  $effect.pre(() => {
    void player.context
    limit = QUEUE_WINDOW
  })
  const queueRows = $derived(queueItems(queue, { autoSection: player.context !== WAVE_CONTEXT, autoOn: autoplay.on, limit, party: isPartyContext(player.context) }))
  const queueTotal = $derived(queue.own.length + queue.auto.length)
  /** Трек Spotify играет из другого сервиса — «играет с SoundCloud» под артистом (пока источник не найден — пусто).
   * У резерва других сервисов сервис уже назван в плашке качества — тут подпись только у Spotify, без повтора. */
  const playsFrom = $derived(track?.ref?.startsWith('sp:') ? playsFromLabel(track.ref, player.via, player.source) : null)
  const duration = $derived(player.durationMs || track?.duration_ms || 0)
  const avatar = $derived(settings.get('player.artist_avatars') ? (track?.artists[0]?.avatar_url ?? null) : null)
  const align = $derived(settings.get('player.title_align'))
  const liked = $derived(library.isLiked(track?.ref))
  const contextTitle = $derived(
    player.contextTitle ??
      (player.context === 'search' ? t('Из поиска') : player.context === 'favorites' ? t('Любимые') : t('Очередь')),
  )
  // играют уже похожие автоплея — источник очереди (плейлист) больше не её, это видно по плашке
  const chipTitle = $derived(player.inAuto ? `${t('Похожее')} · ${contextTitle}` : contextTitle)
  const contextIcon = $derived<'search' | 'heart' | 'queue'>(
    player.context === 'search' ? 'search' : player.context === 'favorites' ? 'heart' : 'queue',
  )

  function openContext() {
    const c = isPartyContext(player.context) ? partyBase(player.context) : player.context
    if (!c) return
    if (c === 'favorites') openRef('favorites')
    else if (c.startsWith('playlist:')) openRef(c.slice(9))
    else if (c.startsWith('album:')) openRef(c.slice(6))
    else if (c.startsWith('artist:')) openRef(c.slice(7))
  }
</script>

<div class="layout q-{settings.get('queue.position')}" class:with-queue={settings.get('queue.show')}>
<div class="top st-{settings.get('player.style')}" style:--cover="{coverSize}px" bind:clientWidth={topW} class:flip={settings.get('player.cover_position') === 'right'}>
  <div class="art" class:vinyl={pstyle === 'vinyl'} class:spin={player.playing} data-fx-cover data-fx-frame>
    <button class="open-full" aria-label={t('Полноэкранный плеер')} title={t('Полноэкранный плеер')} disabled={!track} onclick={() => lyrics.open()}>
      <Cover url={track?.cover_url} size={coverSize} radius={pstyle === 'vinyl' ? '50%' : '18px'} />
      <LoadFx url={track?.cover_url} />
      {#if settings.get('player.visualizer') === 'cover'}
        <!-- визуализатор поверх низа обложки -->
        <span class="viz-cover"><Wave height={70} /></span>
      {/if}
      <!-- при наведении — две стрелки (как у обложки в нижнем плеере): откроется полноэкранный плеер -->
      <span class="expand" aria-hidden="true"><Icon name="expand" size={30} /></span>
    </button>
    {#if settings.get('player.pip_cover') && track?.cover_url}
      <!-- «обложка в обложке»: маленькая чёткая копия в углу поверх большой -->
      {#key track.cover_url}
        <img class="pip" src={offline.src(track.cover_url)} alt="" draggable="false" />
      {/key}
    {/if}
    {#if track}
      <button
        class="on-cover left"
        class:on={liked}
        aria-label={liked ? t('Удалить из Любимых') : t('В Любимые')}
        title={liked ? t('Удалить из Любимых') : t('В Любимые')}
        onclick={() => track && library.toggleLike(track)}
      >
        <span class="ic" use:pulse={liked}><Icon name="heart" size={18} filled={liked} /></span>
      </button>
      <button
        class="on-cover right"
        class:on={wave.isDisliked(track.ref)}
        aria-label={t('Не нравится')}
        title={wave.isDisliked(track.ref) ? t('Снова можно ставить в Sonar Mix') : t('Не нравится, больше не ставить')}
        onclick={() => track && wave.dislike(track)}
      >
        <span class="ic" use:pulse={wave.isDisliked(track.ref)}><Icon name="dislike" size={18} filled={wave.isDisliked(track.ref)} /></span>
      </button>
    {/if}
  </div>

  <div class="side" bind:clientHeight={sideH}>
    <div class="head" style:--align={align} style:--justify={align === 'left' ? 'flex-start' : align === 'right' ? 'flex-end' : 'center'} use:replay={track?.ref}>
      <h1 class="selectable" data-fx-title title={track?.title}>{track?.title ?? t('Ничего не играет')}</h1>
      <p class="artist selectable">
        {#if avatar}<img src={offline.src(avatar)} alt="" />{/if}
        {#if track}
          {#each track.artists as a, i (a.ref + i)}{#if i},&nbsp;{/if}<span
              class="link"
              role="link"
              tabindex="0"
              onclick={() => !hasSelection() && openRef(a.ref)}
              onkeydown={(e) => e.key === 'Enter' && openRef(a.ref)}>{a.name}</span
            >{:else}{track.artist}{/each}
        {:else}
          {t('Найди трек в поиске')}
        {/if}
      </p>
      {#if playsFrom}
        <!-- трек Spotify играет из другого сервиса: подпись под артистом, пока источник не найден — её нет -->
        {#key playsFrom}<p class="plays-from">{playsFrom}</p>{/key}
      {/if}
      <WhyLine {track} />
      <NextUp line />
    </div>

    <div class="seek">
      {#if settings.get('player.visualizer') === 'slider'}
        <!-- «На ползунке»: рисунок и прогресс — одна полоса, невидимый ползунок лежит поверх -->
        <div class="seek-viz">
          <Wave seek height={40} {scrubMs} />
          <div class="seek-hit"><SeekBar times={false} bare onscrub={(ms) => (scrubMs = ms)} /></div>
        </div>
      {:else}
        <SeekBar times={false} />
      {/if}
      <div class="times">
        <span>{formatTime(player.positionMs)}</span>
        <!-- что реально играет и «Свой звук» — маленькими метками у времени окончания -->
        <span class="end">
          <OwnSoundChip onopen={() => speed?.show()} />
          {#if player.quality}
            {#key qualityLabel(player.quality, player.via, player.source)}
              <span class="quality" title={player.source ? t('Выбрано в меню трека: «Играть из»') : t('Что реально играет')}>{qualityLabel(player.quality, player.via, player.source)}</span>
            {/key}
          {/if}
          <span>{formatTime(duration)}</span>
        </span>
      </div>
    </div>

    {#if settings.get('player.visualizer') === 'bar'}<Wave height={52} />{/if}

    <div class="panel controls">
      <button class="menu-btn" aria-label={t('Меню трека')} title={t('Меню трека')} disabled={!track} onclick={(e) => track && trackMenu.openAt({ track }, e.currentTarget)}>
        <Icon name="dots" size={18} />
      </button>
      <div class="main">
        <IconButton
          icon={repeatIcon(player.repeat)}
          label={repeatLabel(player.repeat)}
          active={player.repeat !== 'off'}
      toggle
          disabled={!track}
          onclick={() => player.cycleRepeat()}
        />
        <IconButton icon="prev" label={t('Назад')} filled disabled={!track} onclick={() => player.prev()} />
        <button class="play" class:loading={player.loading} aria-label={player.playing ? t('Пауза') : t('Играть')} disabled={!track} onclick={() => player.toggle()}>
          <PlayPause playing={player.playing} size={26} />
        </button>
        <IconButton icon="next" label={t('Вперёд')} filled disabled={!track} onclick={() => player.next()} />
        <IconButton icon="shuffle" label={shuffleLabel(player.shuffle)} toggle active={player.shuffle} disabled={!track} onclick={() => player.toggleShuffle()} />
      </div>
      <!-- лайк под рукой, рядом с управлением (дизлайк — на обложке) -->
      <IconButton
        icon="heart"
        label={liked ? t('Удалить из Любимых') : t('В Любимые')}
        size={18}
        filled={liked}
        active={liked}
        pulse={liked}
        disabled={!track}
        onclick={() => track && library.toggleLike(track)}
      />
    </div>

    <div class="row">
      <div class="panel volume" onwheel={(e) => player.setVolume(player.volume + (e.deltaY < 0 ? 0.05 : -0.05))}>
        <Icon name={player.volume === 0 ? 'volumeOff' : 'volume'} size={17} />
        <input
          type="range"
          min="0"
          max="1"
          step="0.01"
          value={player.volume}
          aria-label={t('Громкость')}
          style:--fill="{player.volume * 100}%"
          oninput={(e) => player.setVolume(Number(e.currentTarget.value))}
        />
      </div>
      <div class="panel extra">
        <BlendButton />
        <SpeedButton bind:this={speed} />
        <!-- таймер сна — только по тумблеру (Интерфейс → Плеер); уже запущенный видно, чтобы отменить -->
        {#if settings.get('player.sleep_button') || sleep.active}<SleepButton />{/if}
        <EqButton />
        <IconButton icon="layoutFloat" label={mini.open ? t('Закрыть мини-окно') : t('Мини-окно поверх всех окон')} size={17} active={mini.open} onclick={() => mini.toggle()} />
      </div>
    </div>

    {#if player.error}<p class="err">{player.error}</p>{/if}
  </div>
</div>

{#if settings.get('queue.show')}
<section class="panel queue" class:compact={settings.get('queue.view') === 'normal'} transition:slide={{ duration: 260 }}>
  <button class="chip" onclick={openContext} title={t('Открыть источник очереди')}><Icon name={contextIcon} size={14} filled={contextIcon === 'heart'} /> {chipTitle}{#if player.shuffle}<Icon name="shuffle" size={14} />{/if}</button>

  <!-- одна лента на все разделы: трек из «Далее» переезжает в «Сейчас играет», оттуда в «Ранее»;
       каскад — только при открытии очереди, дальше строки двигаются сами -->
  <div class="rows">
    {#each queueRows as row (row.key)}
      <div class="row-slot" animate:glide in:rise={{ y: 6 }} out:xfade={{ duration: 140 }}>
        {#if row.kind === 'head'}
          <h3>{row.section === 'earlier' ? t('Ранее') : row.section === 'now' ? t('Сейчас играет') : t('Далее')}</h3>
        {:else if row.kind === 'track'}
          {@const entry = row.entry}
          <div class="dim" class:on={row.section === 'earlier'}>
          {#if row.section === 'earlier'}
            <TrackRow track={entry.track} variant="queue" onplay={() => player.playPos(entry.pos)} />
          {:else if row.section === 'now'}
            <TrackRow track={entry.track} variant="queue" onplay={() => player.toggle()} />
          {:else}
            <TrackRow track={entry.track} variant="queue" queueAt={entry.pos - player.pos - 1} onplay={() => player.playPos(entry.pos)} />
          {/if}
          </div>
        {:else if row.kind === 'switch'}
          <!-- как «Autoplay related tracks» в SoundCloud: после очереди — похожие, они ниже тумблера -->
          <div class="auto">
            <Switch title={t('Авто похожие')} hint={autoplay.on ? (autoplay.loading && !queue.auto.length ? t('Подбираю похожие…') : t('После очереди играют похожие треки')) : t('Очередь доиграет и остановится')} on={autoplay.on} onchange={(v) => autoplay.set(v)} />
          </div>
        {:else if row.kind === 'divider'}
          <p class="auto-line">{t('Пошли похожие')}</p>
        {:else if row.kind === 'more'}
          <!-- сторож окна: прокрутка подошла — дорисовать ещё -->
          <div class="more" use:nearEnd={{ key: limit, onreach: () => (limit = growLimit(limit, queueTotal)) }}></div>
        {:else if row.kind === 'party'}
          <!-- сет: следующий подбирается по ходу из пула (player/blend/party.svelte.ts) -->
          <p class="empty">{t('остальное по ходу')}</p>
        {:else}
          <p class="empty">{t('Очередь пуста. Включи трек из поиска.')}</p>
        {/if}
      </div>
    {/each}
  </div>
</section>
{/if}
</div>

<style>
  /* ---- стиль плеера (Плеер → Вид, player.style) ---- */
  /* «Пластинка»: просто круглая обложка во всю площадь, медленно вращается, пока играет (без диска и
     иглы — владелец 2026-11-22: «не в буквальном смысле»). Пауза — замирает там, где была. */
  .art.vinyl {
    aspect-ratio: 1;
    border-radius: 50%;
  }
  .art.vinyl .open-full {
    border-radius: 50%;
    overflow: hidden;
    animation: vinyl-spin 24s linear infinite;
    animation-play-state: paused;
  }
  .art.vinyl.spin .open-full {
    animation-play-state: running;
  }
  @keyframes vinyl-spin {
    to {
      rotate: 1turn;
    }
  }
  .art.vinyl .on-cover {
    display: none;
  }
  @media (prefers-reduced-motion: reduce) {
    .art.vinyl .open-full {
      animation: none;
    }
  }
  /* визуализатор на обложке и на ползунке */
  .viz-cover {
    position: absolute;
    left: 0;
    right: 0;
    bottom: 0;
    z-index: 1;
    pointer-events: none;
    color: oklch(1 0 0 / 0.6);
  }
  .viz-cover :global(canvas) {
    color: oklch(1 0 0 / 0.55);
  }
  .seek-viz {
    position: relative;
  }
  .seek-hit {
    position: absolute;
    inset: 0;
  }

  /* очередь снизу (как было) или колонкой слева / справа от плеера (Плеер → Очередь) */
  .layout.with-queue.q-left,
  .layout.with-queue.q-right {
    display: grid;
    grid-template-columns: minmax(0, 1fr) minmax(300px, 360px);
    gap: 18px;
    align-items: start;
  }
  .layout.with-queue.q-left {
    grid-template-columns: minmax(300px, 360px) minmax(0, 1fr);
  }
  .layout.q-left .queue {
    order: -1;
  }
  .layout.q-left .queue,
  .layout.q-right .queue {
    position: sticky;
    top: 0;
    max-height: calc(100vh - 140px);
    margin-top: 0;
    overflow-y: auto;
  }
  .layout.q-left .top,
  .layout.q-right .top {
    grid-template-columns: var(--cover, 280px) minmax(0, 1fr);
  }
  /* обычный вид очереди — компактные строки без обложек */
  .queue.compact :global(.row .art) {
    display: none;
  }
  .queue.compact :global(.row) {
    padding-top: 3px;
    padding-bottom: 3px;
  }
  .top {
    display: grid;
    /* обложка — квадрат высотой с правую колонку (--cover считает скрипт) */
    grid-template-columns: var(--cover, 320px) minmax(0, 1fr);
    gap: 18px;
    align-items: start;
  }
  /* «Позиция обложки: справа» (player.cover_position) */
  .top.flip {
    grid-template-columns: minmax(0, 1fr) var(--cover, 320px);
  }
  .top.flip .art {
    order: 2;
  }
  .art {
    position: relative;
    /* верх обложки — вровень с названием (отступ колонки), низ — с баром громкости */
    margin-top: 30px;
    border-radius: 18px;
    overflow: hidden;
    box-shadow: var(--mono-glow, none);
  }
  .open-full {
    position: relative;
    display: block;
    cursor: pointer;
  }
  .expand {
    position: absolute;
    inset: 0;
    display: grid;
    place-items: center;
    background: rgba(0, 0, 0, 0.32);
    color: #fff;
    opacity: 0;
    transition: opacity var(--normal) var(--ease);
  }
  .expand :global(svg) {
    transform: scale(0.8);
    transition: transform var(--normal) var(--ease);
  }
  .open-full:hover:not(:disabled) .expand {
    opacity: 1;
  }
  .open-full:hover:not(:disabled) .expand :global(svg) {
    transform: none;
  }
  .pip {
    position: absolute;
    top: 14px;
    right: 14px;
    width: 30%;
    aspect-ratio: 1;
    border-radius: 10px;
    object-fit: cover;
    box-shadow:
      0 0 0 1px rgba(255, 255, 255, 0.18),
      0 10px 26px rgba(0, 0, 0, 0.55);
    pointer-events: none;
    animation: pip-in 0.45s var(--ease);
  }
  @keyframes pip-in {
    from {
      opacity: 0;
      transform: translate(8px, -8px) scale(0.85);
    }
  }
  .open-full:disabled {
    cursor: default;
  }
  .on-cover {
    position: absolute;
    bottom: 12px;
    display: grid;
    place-items: center;
    width: 40px;
    height: 40px;
    border-radius: 12px;
    background: rgba(20, 20, 22, 0.55);
    backdrop-filter: blur(10px);
    color: #fff;
  }
  .on-cover.left {
    left: 12px;
  }
  .on-cover.right {
    right: 12px;
  }
  button.on-cover {
    color: rgba(255, 255, 255, 0.75);
    transition:
      transform var(--fast) var(--ease),
      color var(--fast) var(--ease);
  }
  button.on-cover:hover,
  button.on-cover.on {
    color: #fff;
  }
  button.on-cover:active {
    transform: scale(0.9);
  }
  .menu-btn {
    display: grid;
    place-items: center;
    width: 34px;
    height: 34px;
    border-radius: var(--radius-s);
    color: var(--text-2);
  }
  .menu-btn:hover:not(:disabled) {
    background: var(--hover);
    color: var(--text);
  }
  .menu-btn:disabled {
    opacity: 0.35;
  }
  .link {
    cursor: pointer;
  }
  .link:hover {
    color: var(--text);
    text-decoration: underline;
    text-underline-offset: 2px;
  }
  .side {
    display: flex;
    flex-direction: column;
    gap: 12px;
    min-width: 0;
    /* заголовок не жмётся к верху окна и чёлке */
    padding-top: 30px;
  }
  .head {
    display: flex;
    flex-direction: column;
    align-items: var(--justify, center);
    gap: 2px;
    text-align: var(--align, center);
  }
  .head h1 {
    max-width: 100%;
  }
  .head .artist {
    justify-content: var(--justify, center);
  }
  h1 {
    font-size: calc(28px * var(--fs, 1));
    font-weight: 800;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .artist {
    display: flex;
    align-items: center;
    justify-content: center;
    gap: 6px;
    margin: 4px 0 0;
    color: var(--text-2);
    font-size: calc(14px * var(--fs, 1));
  }
  .artist img {
    width: 18px;
    height: 18px;
    border-radius: 50%;
    object-fit: cover;
  }
  .seek {
    margin-top: 8px;
  }
  .times {
    display: flex;
    justify-content: space-between;
    align-items: baseline;
    gap: 10px;
    /* высота не зависит от меток качества и «Свой звук» — строка не прыгает, когда они появляются */
    height: calc(18px * var(--fs, 1));
    margin-top: 6px;
    font-size: calc(11px * var(--fs, 1));
    color: var(--text-3);
    font-variant-numeric: tabular-nums;
  }
  /* метки качества / «Свой звук» и время окончания — справа, на одной базовой линии */
  .end {
    display: flex;
    align-items: baseline;
    justify-content: flex-end;
    gap: 8px;
    min-width: 0;
  }
  .end :global(.own) {
    flex-shrink: 1;
    min-width: 0;
    padding: 0 6px;
    font-size: calc(9.5px * var(--fs, 1));
    line-height: 1.4;
  }
  .plays-from {
    margin: 2px 0 0;
    animation: tab-in var(--normal) var(--ease);
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-3);
  }
  .quality {
    flex-shrink: 0;
    animation: tab-in var(--normal) var(--ease);
    padding: 0 6px;
    border-radius: 999px;
    border: 1px solid var(--border-strong);
    font-size: calc(9.5px * var(--fs, 1));
    font-weight: 600;
    letter-spacing: 0.02em;
    line-height: 1.4;
    color: var(--text-2);
  }
  .panel {
    border: 1px solid var(--card-line);
    box-shadow: var(--sheen);
    border-radius: 16px;
    background: var(--plate);
  }
  .controls {
    display: grid;
    grid-template-columns: auto 1fr auto;
    align-items: center;
    height: 64px;
    padding: 0 12px;
  }
  .main {
    display: flex;
    justify-content: center;
    align-items: center;
    gap: 10px;
  }
  .play {
    display: grid;
    place-items: center;
    width: 44px;
    height: 44px;
    color: var(--text);
    transition: transform var(--fast) var(--ease);
  }
  .play:active:not(:disabled) {
    transform: scale(0.9);
  }
  .play:disabled {
    opacity: 0.35;
    cursor: default;
  }
  .play.loading {
    animation: pulse 1s ease-in-out infinite;
  }
  @keyframes pulse {
    50% {
      opacity: 0.5;
    }
  }
  .row {
    display: grid;
    grid-template-columns: minmax(0, 1fr) auto;
    gap: 10px;
  }
  .volume {
    display: flex;
    align-items: center;
    gap: 14px;
    height: 40px;
    padding: 0 16px;
    color: var(--text-2);
  }
  .volume input {
    flex: 1;
    height: 3px;
    margin: 0;
    appearance: none;
    border-radius: 3px;
    background: linear-gradient(to right, var(--text) var(--fill), var(--surface-3) var(--fill));
    cursor: pointer;
  }
  .volume input::-webkit-slider-thumb {
    appearance: none;
    width: 3px;
    height: 3px;
  }
  .extra {
    display: flex;
    align-items: center;
    /* скорость / тональность и эквалайзер — не вплотную друг к другу */
    gap: 6px;
    height: 40px;
    padding: 0 4px;
  }
  .err {
    margin: 0;
    color: var(--danger);
    font-size: calc(13px * var(--fs, 1));
    text-align: center;
  }
  .queue {
    margin-top: 18px;
    padding: 14px 12px 10px;
    border-radius: 18px;
  }
  .chip {
    display: inline-flex;
    align-items: center;
    gap: 8px;
    height: 32px;
    padding: 0 14px;
    border-radius: 999px;
    border: 1px solid var(--border-strong);
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-2);
  }
  h3 {
    margin: 16px 6px 6px;
    font-size: calc(12px * var(--fs, 1));
    font-weight: 600;
    color: var(--text-3);
  }
  .auto-line {
    margin: 8px 6px 2px;
    padding-top: 6px;
    border-top: 1px solid color-mix(in srgb, var(--text) 8%, transparent);
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-3);
  }
  .auto {
    margin: 10px 6px 4px;
    padding-top: 6px;
    border-top: 1px solid color-mix(in srgb, var(--text) 8%, transparent);
    font-size: calc(13px * var(--fs, 1));
  }
  /* сторож окна очереди — невидимая строка в самом низу */
  .more {
    height: 1px;
  }
  /* строки вне экрана не раскладываются и не рисуются — прокрутка и скрытие элементов не тормозят */
  .row-slot {
    content-visibility: auto;
    contain-intrinsic-size: auto 56px;
  }
  .empty {
    margin: 4px 6px;
    color: var(--text-3);
  }
  /* «Ранее» — приглушённо, при наведении ярче; клик — сыграть снова (приглушает обёртка, а не сама
     строка: прозрачность строки занята каскадом и появлением) */
  .dim {
    transition: opacity var(--fast) var(--ease);
  }
  .dim.on {
    opacity: 0.55;
  }
  .dim.on:hover,
  .dim.on:focus-within {
    opacity: 0.9;
  }
  @media (prefers-reduced-motion: reduce) {
    .play.loading {
      animation: none;
    }
  }
  .ic {
    display: grid;
    place-items: center;
  }
</style>
