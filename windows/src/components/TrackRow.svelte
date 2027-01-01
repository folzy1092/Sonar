<script lang="ts">
  import '../theme/library.css'
  // Строка трека (pc/Screenshot_28): обложка со значком источника, название, исполнители
  // (ссылки на их страницы), прослушивания, значки, ❤, длительность, ⋮. Правый клик — то же меню трека.
  import { moveCover } from '../lib/cover-journey'
  import Cover from './Cover.svelte'
  import Icon from './Icon.svelte'
  import SourceIcon from './SourceIcon.svelte'
  import { byId, serviceOf } from '../lib/services'
  import { playsFromLabel } from '../lib/fallback'
  import { pulse } from '../lib/pulse'
  import type { ListTrack, PlaylistMember, Track } from '../lib/api'
  import { library } from '../lib/library.svelte'
  import { toast } from '../lib/toast.svelte'
  import { trackMenu } from '../lib/menu.svelte'
  import { hasSelection } from '../lib/selection'
  import { openRef, router } from '../app/router.svelte'
  import { search } from '../app/search.svelte'
  import { hasArtist, isMissingLocal, servicesQuery } from '../lib/local'
  import { formatTime, player } from '../player/player.svelte'
  import { settings } from '../lib/settings.svelte'
  import { compact } from '../lib/format'
  import { t, tn, lang } from '../lib/i18n.svelte'
  import { ownSound } from '../lib/own-sound.svelte'
  import { removedTracks } from '../lib/removed-tracks.svelte'
  import { pop } from '../lib/motion'
  import { offline } from '../lib/offline.svelte'
  import { downloads } from '../lib/downloads.svelte'

  import type { QueueEntry } from '../player/queue-view'

  interface Props {
    track: Track
    searchKey?: string
    index?: number
    /** list — поиск и списки (колонка альбома); queue — очередь плеера (компактно); top — популярное артиста;
     *  album — внутри альбома (pc/album.png): номер, без обложки, длительность в капсуле; ❤ есть (решение 2026-12-08). */
    variant?: 'list' | 'queue' | 'top' | 'album'
    /** Когда добавлен (Любимые, плейлист) — для шапки меню. */
    addedAt?: number
    /** Строка своего плейлиста — в меню появится «Убрать из плейлиста». */
    playlistId?: string
    itemId?: string
    /** Строка «Далее» в очереди плеера (номер в upNext) — в меню «Убрать из очереди». */
    queueAt?: number
    queueEntry?: QueueEntry
    /** Совместный плейлист: кто добавил трек — маленький аватар перед ❤. */
    addedBy?: PlaylistMember | null
    /** Пояснение вместо колонки альбома (подборки: почему трек здесь). */
    note?: string
    /** Режим выбора (только `list`): слева кружок-чекбокс, клик по строке отмечает трек, а не играет его. */
    selecting?: boolean
    selected?: boolean
    /** Отметили или сняли отметку; `shift` — выделить диапазон от прошлой отметки. */
    onselect?: (shift: boolean) => void
    /** Короткая подпись справа перед длительностью (страница исполнителя: дата выхода, лайки при сортировке). */
    stat?: string
    /** Подсказка к `stat`. */
    statTitle?: string
    onlockedremove?: () => void
    canAct?: (row: Track) => boolean
    onremove?: (row: Track) => void
    /** На экране предложения строка не управляет уже играющей копией. */
    preview?: boolean
    onplay: () => void
  }

  let { track, searchKey, index, variant = 'list', addedAt, playlistId, itemId, queueAt, queueEntry, addedBy, note, selecting = false, selected = false, onselect, stat, statTitle, onlockedremove, canAct, onremove, preview = false, onplay }: Props = $props()
  const ownContext = $derived(playlistId ? `playlist:${playlistId}` : null)
  const isCurrent = $derived.by(() => {
    if (onlockedremove || preview) return false
    if (queueEntry) return player.entryIds[player.order[player.pos]] === queueEntry.id
    if (player.current?.ref !== track.ref) return false
    if (ownContext) return player.context === ownContext && !!itemId && (player.current as Partial<ListTrack>).item_id === itemId
    return !player.context?.startsWith('playlist:pl_')
  })
  const pin = $derived(queueEntry ? player.pinRanks.get(queueEntry.id) : undefined)
  const origin = $derived(queueEntry?.manual ? t('Добавлено вручную') : queueEntry?.auto ? t('Похожее') :
    queueEntry && player.manualIndices.size && player.context !== 'wave' ? (player.contextTitle || t('Из списка')) : '')
  /** Текущий трек Spotify играет из другого сервиса — подпись «играет с SoundCloud» (пока источник не найден — пусто). */
  const playsFrom = $derived(isCurrent ? playsFromLabel(track.ref, player.via, player.source) : null)
  const queueLabel = $derived(origin)
  const liked = $derived(library.isLiked(track.ref))
  const target = $derived.by(() => {
    // Меню может пережить смену позиции или состава списка.
    const row = track, check = canAct, remove = onremove
    return { track, addedAt, playlistId, itemId, queueAt, queueId: queueEntry?.id,
      canAct: check && (() => check(row)), remove: remove && (() => remove(row)) }
  })
  /** Файл с этого компьютера пропал — серая строка «Файл не найден» и «Найти в сервисах». */
  const missing = $derived(isMissingLocal(track))
  /** Скачивание (`docs/OFFLINE.md` §8.2): в очереди, качается, скачано или не скачалось. */
  const dl = $derived(downloads.stateOf(track.ref))
  const dlTitle = $derived(
    dl === 'queued' ? t('В очереди на скачивание') : dl === 'active' ? t('Скачивается') : dl === 'done' ? t('Скачано') : t('Не скачалось'),
  )
  const LOCALES = { ru: 'ru-RU', en: 'en-US', uk: 'uk-UA', es: 'es-ES', de: 'de-DE', pl: 'pl-PL' } as const

  /** Пропавший файл — тот же трек в сервисах: запрос «исполнитель название» в поиске. */
  function findInServices(e?: Event) {
    e?.stopPropagation()
    search.query = servicesQuery(track)
    router.go('search')
  }

  function activate(e: MouseEvent | KeyboardEvent) {
    // Выделение за пределами строки остаётся в WebView после клика по ней.
    if (e instanceof MouseEvent && e.currentTarget instanceof Node && hasSelection(e.currentTarget)) return
    if (selecting) return onselect?.(e.shiftKey)
    if (onlockedremove) return toast.show(t('За лимитом этого плейлиста'))
    if (canAct && !canAct(track)) return
    if (missing) return findInServices()
    if (preview) return onplay()
    if (!isCurrent && track.available && variant==='list') {
      const ref = track.ref
      moveCover('list',()=>player.current?.ref===ref,e.currentTarget)
    }
    if (isCurrent) void player.command('toggle')
    // «Добавлять следующие» выключено — играет только нажатый трек, без хвоста списка
    else if (!settings.get('queue.add_following') && variant !== 'queue') void player.playList([track], 0, ownContext)
    else onplay()
  }

  function onKey(e: KeyboardEvent) {
    if (e.target !== e.currentTarget) return
    if (e.key === 'Enter' || e.key === ' ') {
      e.preventDefault()
      activate(e)
    }
  }

  function openArtist(e: MouseEvent, ref: string) {
    if (selecting) return // клик на имя в режиме выбора должен дойти до строки
    e.stopPropagation()
    if (!hasSelection()) openRef(ref)
  }
</script>

<div
  class="row {variant}"
  data-track-row
  data-item-id={itemId}
  class:current={isCurrent}
  class:compactQueue={!!queueEntry && settings.get('queue.view') === 'normal'}
  class:limited={!!onlockedremove}
  class:off={!track.available && !missing}
  class:missing
  class:numbered={index !== undefined}
  class:selecting
  class:selected={selecting && selected}
  role="button"
  data-search-key={searchKey}
  aria-keyshortcuts={searchKey ? 'Shift+Enter Shift+F10' : undefined}
  tabindex="0"
  aria-current={queueEntry && isCurrent ? 'true' : undefined}
  aria-pressed={selecting ? selected : undefined}
  onclick={activate}
  onkeydown={onKey}
  oncontextmenu={(e) => {
    e.preventDefault()
    if (queueEntry && selecting) return
    if (onlockedremove) return toast.show(t('За лимитом этого плейлиста'))
    trackMenu.open(target, e.clientX, e.clientY, e.currentTarget)
  }}
>
  {#if selecting}
    <span class="pick" class:on={selected} aria-hidden="true"><Icon name="check" size={13} stroke={3} /></span>
  {/if}
  {#if index !== undefined}
    <span class="num">
      {#if isCurrent && player.playing}
        <span class="eq idle-pause" aria-label={t('Играет')}><i></i><i></i><i></i></span>
      {:else}
        {index + 1}
      {/if}
    </span>
  {/if}
  {#if variant !== 'album'}
    <span class="art">
      <Cover url={track.cover_url} size={variant === 'list' ? 44 : 42}
        layoutSize={variant === 'list' ? 'var(--library-cover, 44px)' : 'var(--library-cover, 42px)'} source={variant === 'queue' ? null : track.ref} />
      {#if !onlockedremove}<span class="hover-play"><Icon name={isCurrent && player.playing ? 'pause' : 'play'} size={16} filled /></span>{/if}
    </span>
  {/if}
  <span class="meta">
    {#if queueLabel}<span class="queue-label" title={queueLabel}>{queueLabel}</span>{/if}
    <span class="title">{#if pin}<span class="queue-pin" role="img" aria-label={t('Закреплённые треки') + ' · ' + pin} title={t('Закреплённые треки')}><Icon name="pin" size={13} />{pin}</span>{/if}{track.title.trim() ? track.title : t('Неизвестный трек')}{#if track.explicit}<span class="e" title={t('Нецензурная лексика')}>E</span>{/if}</span>
    <span class="artist" title={origin || undefined}>
      {#if origin}<span class="plays-from short-origin">{origin} · </span>{/if}
      {#each track.artists as a, i (a.ref + i)}{#if i},&nbsp;{/if}<span
          class="link"
          role="link"
          tabindex="-1"
          onclick={(e) => openArtist(e, a.ref)}
          onkeydown={() => {}}>{a.name}</span
        >{:else}{hasArtist(track) ? track.artist : t('Неизвестный исполнитель')}{/each}
      {#if missing && variant !== 'list'}<span class="gone"> · {t('Файл не найден')}</span>{/if}
      {#if playsFrom}<span class="plays-from"> · {playsFrom}</span>{/if}
    </span>
    {#if onlockedremove}
      <span class="limit-reason"><Icon name="lock" size={14} />{t('За лимитом этого плейлиста')}</span>
    {/if}
  </span>
  {#if variant === 'list'}
    <span class="album" title={note || undefined}>{#if missing}<span class="gone">{t('Файл не найден')}</span>{:else if note}{note}{:else}{track.album?.title ?? ''}{/if}</span>
  {/if}
  <span class="end">
    {#if missing}
      <button class="find-svc" title={t('Найти «{query}» в сервисах', { query: servicesQuery(track) })} onclick={findInServices}>
        <Icon name="search" size={13} />{t('Найти в сервисах')}
      </button>
    {/if}
    {#if track.plays != null && variant !== 'queue'}
      <!-- число прослушиваний на сервисе (SoundCloud отдаёт, Яндекс — нет) -->
      <span class="plays" title="{track.plays.toLocaleString(LOCALES[lang()])} {tn(track.plays, ['прослушивание', 'прослушивания', 'прослушиваний'])}">
        <Icon name="play" size={11} filled stroke={0} />{compact(track.plays)}
      </span>
    {/if}
    <span class="indicators">
      {#if stat}
        <span class="stat" title={statTitle}>{stat}</span>
      {/if}
      {#if addedBy}
        {@const who = addedBy.display_name || addedBy.username}
        <span class="adder" title={t('Добавил(а) {name}', { name: who })}>
          {#if addedBy.avatar_url}<img src={offline.src(addedBy.avatar_url)} alt="" loading="lazy" draggable="false" />{:else}{[...who][0].toUpperCase()}{/if}
        </span>
      {/if}
      {#if settings.get('appearance.show_sources') && serviceOf(track.ref)}
        <!-- Интерфейс → Вид → «Показывать площадки»: откуда трек, рядом с длительностью -->
        {@const service = serviceOf(track.ref)!}
        <span class="src"><SourceIcon {service} size={variant === 'queue' ? 18 : 14} />
          {#if variant === 'queue'}<span class="service-name" aria-hidden="true">{t(byId(service)?.name ?? service)}</span>{/if}
        </span>
      {/if}
      {#if removedTracks.refs.has(track.ref)}
        <span class="gone" title={t('Трек удалён с SoundCloud — возможно, по жалобе правообладателя. Это не ошибка Sonar')} transition:pop={{ scale: 0.6 }}><Icon name="x" size={13} /></span>
      {/if}
      {#if ownSound.refs.has(track.ref)}
        <!-- свой звук трека («Для этого трека») — скорость, тон, реверб или эквалайзер только у него -->
        <span class="own" title={t('Свой звук трека')} transition:pop={{ scale: 0.6 }}><Icon name="adjustments" size={13} /></span>
      {/if}
      {#if dl && dl !== 'unsupported'}
        <span class="dl {dl}" title={dlTitle} transition:pop={{ scale: 0.6 }}><Icon name={dl === 'failed' ? 'x' : 'cloudDown'} size={13} /></span>
      {/if}
    </span>
    <!-- быстрый лайк: тот же путь, что меню и нижний плеер; клик не запускает трек.
         Вплотную к длительности: значки скачивания и звука появляются левее и ❤ не сдвигают -->
    <button
      class="like"
      class:on={liked}
      aria-label={liked ? t('Удалить из Любимых') : t('В Любимые')}
      title={liked ? t('Удалить из Любимых') : t('В Любимые')}
      onclick={(e) => (e.stopPropagation(), library.toggleLike(track))}
    >
      <span class="ic" use:pulse={liked}><Icon name="heart" size={15} filled={liked} /></span>
    </button>
    {#if variant === 'list'}
      <span class="dur">{formatTime(track.duration_ms)}</span>
    {:else}
      <span class="pill">
        {#if variant !== 'queue' && isCurrent && player.playing}
          <span class="eq small idle-pause"><i></i><i></i><i></i></span>
        {:else}
          {formatTime(track.duration_ms)}
        {/if}
      </span>
    {/if}
    {#if onlockedremove}
      <button class="dots" aria-label={t('Убрать из плейлиста')} title={t('Убрать из плейлиста')}
        onclick={(e) => { e.stopPropagation(); onlockedremove?.() }}>
        <Icon name="trash" size={16} />
      </button>
    {:else}
    <button
      class="dots"
      aria-label={t('Меню трека')}
      title={t('Меню трека')}
      onclick={(e) => (e.stopPropagation(), trackMenu.openAt(target, e.currentTarget))}
    >
      <Icon name="dots" size={16} />
    </button>
    {/if}
  </span>
</div>

<style>
  .row {
    display: grid;
    grid-template-columns: auto minmax(0, 2fr) minmax(0, 1fr) auto;
    align-items: center;
    gap: 14px;
    width: 100%;
    padding: 6px 8px 6px 8px;
    border-radius: var(--radius-m);
    text-align: left;
    cursor: pointer;
    outline-offset: -2px;
    transition: background var(--fast) var(--ease);
  }
  .limited .art { opacity: 0.3; }
  .limited .title, .limited .artist, .limited .album { color: var(--text-2); }
  .row.limited .dots { opacity: 1; }
  .limit-reason {
    display: grid;
    grid-template-columns: 14px minmax(0, 1fr);
    align-items: center;
    gap: var(--sp-1);
    overflow-wrap: anywhere;
    color: var(--text);
    font-size: var(--library-note);
  }
  .row.numbered {
    grid-template-columns: auto auto minmax(0, 2fr) minmax(0, 1fr) auto;
  }
  .row.selecting {
    grid-template-columns: 22px auto minmax(0, 2fr) minmax(0, 1fr) auto;
  }
  /* Колонки коллекции зависят от ширины списка, а не от самой длинной строки.
     Это работает и для виртуализированных/перетаскиваемых строк без измерения соседей. */
  :global(.track-table) {
    container: track-table / inline-size;
  }
  :global(.track-table) .row.list {
    --leading: [art] var(--library-cover, 44px);
    --actions: calc(140px + 9em);
    grid-template-columns: var(--leading) [meta] minmax(0, 3fr) [note] minmax(0, 2fr) [end] var(--actions);
  }
  :global(.track-table) .row.selecting {
    --leading: 22px [art] var(--library-cover, 44px);
  }
  :global(.track-table) .list .end {
    display: grid;
    grid-template-columns: calc(16px + 5.3em) minmax(0, 1fr) 28px max(36px, 4.2ch) 28px;
    column-gap: 8px;
    row-gap: 2px;
  }
  :global(.track-table) .list .plays {
    grid-area: 1 / 1;
    justify-content: flex-start;
    white-space: nowrap;
  }
  .indicators {
    display: contents;
  }
  :global(.track-table) .list .indicators {
    grid-area: 1 / 2;
    display: flex;
    flex-wrap: wrap;
    justify-content: flex-end;
    align-items: center;
    gap: 4px;
    min-width: 0;
  }
  :global(.track-table) .list .like { grid-area: 1 / 3; }
  :global(.track-table) .list .dur { grid-area: 1 / 4; }
  :global(.track-table) .list .dots { grid-area: 1 / 5; }
  :global(.track-table) .list .find-svc {
    grid-column: 1 / -1;
    grid-row: 2;
    justify-self: end;
    max-width: 100%;
    white-space: normal;
    height: auto;
    min-height: 28px;
  }
  @container track-table (max-width: 760px) {
    :global(.track-table) .row.list {
      grid-template-columns: var(--leading) [meta] minmax(0, 1fr) [end] var(--actions);
      gap: 0 10px;
    }
    :global(.track-table) .list .art { grid-column: art; grid-row: 1 / 3; }
    :global(.track-table) .list .pick { grid-column: 1; grid-row: 1 / 3; }
    :global(.track-table) .list .meta { grid-column: meta; grid-row: 1; }
    :global(.track-table) .list .album {
      grid-column: meta;
      grid-row: 2;
      white-space: normal;
      overflow-wrap: anywhere;
    }
    :global(.track-table) .list .end { grid-column: end; grid-row: 1 / 3; }
  }
  @container track-table (max-width: 520px) {
    :global(.track-table) .row.list { grid-template-columns: var(--leading) [meta] minmax(0, 1fr); }
    :global(.track-table) .list .end { grid-column: 1 / -1; grid-row: 3; }
  }
  .row.selected,
  .row[data-search-key]:focus {
    background: var(--hover);
  }
  .row.selecting:hover .hover-play {
    opacity: 0;
  }
  .pick {
    display: grid;
    place-items: center;
    width: 22px;
    height: 22px;
    border-radius: 50%;
    border: 1.5px solid var(--border-strong);
    color: transparent;
    transition:
      background var(--fast) var(--ease),
      border-color var(--fast) var(--ease),
      color var(--fast) var(--ease),
      transform var(--fast) var(--ease);
  }
  .row:hover .pick:not(.on) {
    border-color: var(--text-3);
  }
  .pick.on {
    background: var(--accent);
    border-color: var(--accent);
    color: var(--accent-ink);
    transform: scale(1.06);
  }
  .row.queue,
  .row.top {
    grid-template-columns: auto minmax(0, 1fr) auto;
    padding: 6px 6px 6px 6px;
  }
  .row.queue.selecting {
    grid-template-columns: 20px auto minmax(0, 1fr);
    gap: var(--sp-2);
  }
  .row.queue.selecting .end { display: none; }
  .row.queue.selecting .pick { animation: queue-pick-in var(--fast) var(--ease); }
  @keyframes queue-pick-in { from { opacity: 0; } to { opacity: 1; } }
  .row.queue.numbered,
  .row.top.numbered {
    grid-template-columns: auto auto minmax(0, 1fr) auto;
  }
  .row.album {
    grid-template-columns: auto minmax(0, 1fr) auto;
    gap: 18px;
    padding: 9px 8px 9px 4px;
  }
  .row.album .title {
    font-weight: 500;
  }
  .row.album .dots {
    opacity: 1;
  }
  .row:hover {
    background: var(--hover);
  }
  .row.off {
    opacity: 0.45;
  }
  /* пропавший файл: серое всё, кроме кнопки «Найти в сервисах» */
  .row.missing > :not(.end),
  .row.missing .end > :not(.find-svc):not(.indicators),
  .row.missing .indicators > * {
    opacity: 0.45;
  }
  .gone {
    color: var(--danger);
  }
  .find-svc {
    display: flex;
    align-items: center;
    gap: 6px;
    height: 28px;
    padding: 0 12px;
    border-radius: 999px;
    background: var(--plate);
    border: 1px solid var(--card-line);
    color: var(--text-2);
    font-size: calc(12px * var(--fs, 1));
    font-weight: 600;
    white-space: nowrap;
    transition:
      color var(--fast) var(--ease),
      background var(--fast) var(--ease),
      transform var(--fast) var(--ease);
  }
  .find-svc:hover {
    color: var(--text);
    background: var(--hover);
  }
  .find-svc:active {
    transform: scale(0.96);
  }
  .end {
    display: flex;
    align-items: center;
    gap: 10px;
  }
  .row.queue {
    container: queue-track / inline-size;
    grid-template-columns: auto minmax(0, 1fr) auto;
    column-gap: var(--sp-2);
  }
  .queue.compactQueue:not(.selecting) { grid-template-columns: minmax(0, 1fr) auto; }
  .queue.compactQueue.selecting { grid-template-columns: 20px minmax(0, 1fr); }
  .queue.compactQueue .art { display: none; }
  .row.queue .like, .row.queue .dots { opacity: 1; }
  .queue .like:not(.on), .queue .dots { color: var(--text-2); }
  .queue .like :global(svg) { width: 18px; height: 18px; }
  .queue-pin { display:inline-flex; align-items:center; gap:2px; margin-right:var(--sp-1); color:var(--accent); font-size:var(--fs-meta); }
  .queue-label, .service-name { display: none; }
  @container queue-track (min-width: 718px) {
    .queue .src { display: inline-flex; gap: var(--sp-2); min-width: 132px; }
    .service-name { display: inline; color: var(--text-2); font-size: calc(13px * var(--fs, 1)); }
    .queue .like, .queue .dots { width: 40px; height: 40px; }
    .row.queue .dots { flex-basis: 40px; }
    .queue .like :global(svg) { width: 20px; height: 20px; }
  }
  @container queue-track (min-width: 968px) {
    .queue:not(.compactQueue) .art {
      --library-cover: 48px;
      margin-block: 2px;
      margin-right: var(--sp-2);
    }
    .queue .meta:has(.queue-label) {
      display: grid;
      grid-template-columns: minmax(0, 1.3fr) minmax(0, 1fr);
      column-gap: var(--sp-4);
    }
    .queue-label {
      display: block;
      grid-area: 1 / 2 / 3 / 3;
      align-self: center;
      overflow: hidden;
      text-overflow: ellipsis;
      white-space: nowrap;
      color: var(--text-2);
      font-size: calc(13px * var(--fs, 1));
    }
    .short-origin { display: none; }
  }
  .row.queue .end {
    gap: var(--queue-end-gap);
  }
  .row.queue .pill {
    flex: 0 0 var(--queue-duration);
    white-space: nowrap;
  }
  .row.queue .dots {
    flex: 0 0 var(--queue-dots);
  }
  .adder {
    display: grid;
    place-items: center;
    width: 20px;
    height: 20px;
    flex-shrink: 0;
    border-radius: 50%;
    overflow: hidden;
    background: var(--surface-3);
    color: var(--text-2);
    font-size: 10px;
    font-weight: 700;
  }
  .adder img {
    width: 100%;
    height: 100%;
    object-fit: cover;
  }
  .like,
  .dots {
    display: grid;
    place-items: center;
    width: 28px;
    height: 28px;
    border-radius: var(--radius-s);
    color: var(--text-3);
    transition:
      color var(--fast) var(--ease),
      opacity var(--fast) var(--ease),
      transform var(--fast) var(--ease);
  }
  .like:hover,
  .dots:hover {
    color: var(--text);
  }
  .dots:active {
    transform: scale(0.88);
  }
  .like.on {
    color: var(--accent);
  }
  /* ❤ без лайка и ⋮ — только при наведении, чтобы список был спокойным */
  .like:not(.on),
  .dots {
    opacity: 0;
  }
  .row:hover .like,
  .row:hover .dots,
  .row[data-search-key]:focus .like,
  .row[data-search-key]:focus .dots,
  .row:focus-visible .like,
  .row:focus-visible .dots,
  .row:has(:focus-visible) .like,
  .row:has(:focus-visible) .dots {
    opacity: 1;
  }
  .pill {
    display: grid;
    place-items: center;
    min-width: 40px;
    height: 24px;
    padding: 0 8px;
    border-radius: 999px;
    border: 1px solid var(--border-strong);
    font-size: calc(11px * var(--fs, 1));
    color: var(--text-2);
    font-variant-numeric: tabular-nums;
  }
  .eq.small {
    height: 9px;
  }
  .num {
    width: 26px;
    text-align: center;
    font-variant-numeric: tabular-nums;
    color: var(--text-3);
  }
  .art {
    position: relative;
    border-radius: var(--radius-s);
    overflow: hidden;
  }
  .hover-play {
    position: absolute;
    inset: 0;
    display: grid;
    place-items: center;
    background: rgba(0, 0, 0, 0.5);
    color: #fff;
    opacity: 0;
    transition: opacity var(--fast) var(--ease);
  }
  .row:hover .hover-play {
    opacity: 1;
  }
  .meta {
    display: flex;
    flex-direction: column;
    min-width: 0;
  }
  .title,
  .artist,
  .album {
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .title {
    font-weight: 600;
  }
  .current .title {
    color: var(--accent);
  }
  .e {
    display: inline-block;
    margin-left: 6px;
    padding: 0 4px;
    border-radius: 3px;
    background: var(--surface-3);
    color: var(--text-2);
    font-size: calc(10px * var(--fs, 1));
    font-weight: 700;
    vertical-align: 2px;
  }
  .artist,
  .album {
    font-size: calc(13px * var(--fs, 1));
    color: var(--text-3);
  }
  .plays-from {
    font-size: calc(12px * var(--fs, 1));
  }
  .link:hover {
    color: var(--text-2);
    text-decoration: underline;
    text-underline-offset: 2px;
  }
  .plays {
    display: inline-flex;
    align-items: center;
    gap: 5px;
    min-width: 54px;
    justify-content: flex-end;
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-3);
    font-variant-numeric: tabular-nums;
  }
  .stat {
    flex: none;
    min-width: 54px;
    text-align: right;
    white-space: nowrap;
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-3);
    font-variant-numeric: tabular-nums;
  }
  .src {
    display: grid;
    place-items: center;
    flex: none;
    opacity: 0.85;
  }
  .own {
    display: grid;
    place-items: center;
    flex: none;
    color: var(--accent);
    opacity: 0.85;
  }
  .gone {
    display: grid;
    place-items: center;
    flex: none;
    color: var(--danger);
    opacity: 0.85;
  }
  .dl {
    display: grid;
    place-items: center;
    flex: none;
    color: var(--text-3);
    transition: color 0.3s var(--ease), opacity 0.3s var(--ease);
  }
  .dl.queued {
    opacity: 0.5;
  }
  .dl.active {
    color: var(--accent);
    animation: dl-breathe 1.4s var(--ease) infinite alternate;
  }
  .dl.done {
    color: var(--accent);
    opacity: 0.85;
  }
  .dl.failed {
    color: var(--danger);
  }
  @keyframes dl-breathe {
    from {
      opacity: 0.45;
    }
    to {
      opacity: 1;
    }
  }
  @media (prefers-reduced-motion: reduce) {
    .dl.active {
      animation: none;
    }
  }
  .dur {
    min-width: 36px;
    text-align: right;
    font-size: calc(13px * var(--fs, 1));
    color: var(--text-3);
    font-variant-numeric: tabular-nums;
  }
  .eq {
    display: inline-flex;
    align-items: flex-end;
    gap: 2px;
    height: 12px;
  }
  .eq i {
    width: 3px;
    background: var(--accent);
    border-radius: 1px;
    animation: eq 0.9s ease-in-out infinite;
  }
  .eq i:nth-child(2) {
    animation-delay: -0.3s;
  }
  .eq i:nth-child(3) {
    animation-delay: -0.6s;
  }
  @keyframes eq {
    0%,
    100% {
      height: 30%;
    }
    50% {
      height: 100%;
    }
  }
  .ic {
    display: grid;
    place-items: center;
  }
  :global([data-library-rows]) .row {
    column-gap: var(--library-row-gap);
    min-height: var(--library-row-height);
    padding-block: var(--library-row-pad);
    font-size: var(--library-title);
  }
  :global([data-library-rows]) .row:hover { background: var(--library-hover) }
  :global([data-library-rows]) .row :is(.artist, .album, .dur) {
    color: var(--library-ink);
    font-size: var(--library-note);
  }
  :global([data-library-rows]) .row :is(.stat, .plays, .pill) { font-size: var(--library-detail) }
  :global([data-library-rows]) .row .pill {
    height: auto;
    min-height: 24px;
    background: var(--library-plate);
    border-color: var(--library-outline);
  }
  :global([data-library-rows]) .row :is(.like, .dots) {
    width: var(--library-action);
    height: var(--library-action);
    opacity: 1;
  }
  :global([data-library-rows]) .row.list .end {
    grid-template-columns: calc(16px + 5.3em) minmax(0, 1fr) var(--library-action) max(36px, 6ch) var(--library-action);
  }
  :global([data-library-rows]) .row :is(.like, .dots) :global(svg) {
    width: var(--library-icon);
    height: var(--library-icon);
  }
  /* При крупном тексте 30em наступают раньше, чем узкий порог в пикселях. */
  @container track-table (max-width: 30em) {
    :global([data-library-rows]) .row.list {
      grid-template-columns: var(--leading) [meta] minmax(0, 1fr);
      row-gap: var(--sp-1);
    }
    :global([data-library-rows]) .row.list .art { grid-column: art; grid-row: 1 / 3 }
    :global([data-library-rows]) .row.list .pick { grid-column: 1; grid-row: 1 / 3 }
    :global([data-library-rows]) .row.list .meta { grid-column: meta; grid-row: 1 }
    :global([data-library-rows]) .row.list .album { grid-column: meta; grid-row: 2 }
    :global([data-library-rows]) .row.list .end { grid-column: 1 / -1; grid-row: 3 }
  }
</style>
