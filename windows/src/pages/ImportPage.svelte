<script lang="ts">
  import ApplePlaylistFile from '../components/ApplePlaylistFile.svelte'
  import AppleCatalogSearch from '../components/AppleCatalogSearch.svelte'
  import { appleFileSource } from '../lib/apple-playlist-file'
  import CatalogExternalCard from '../components/CatalogExternalCard.svelte'
  import { catalogExternalLink, appleCollectionUrl, blockedCatalogInput } from '../lib/catalog-external'
  // Перенос плейлиста по ссылке (NEXT_PROMPT этап 5): Spotify, YouTube Music, Яндекс, SoundCloud
  // или Apple Music → каждому треку пара в подключённых сервисах (сверка резервного сервиса, этап 4).
  // Строки появляются каскадом и оживают по мере поиска (событие `import:progress`), сверху —
  // «Нашлось N из M»; ненайденные — отдельным списком с «Искать вручную»; внизу — «Создать плейлист».
  // Состояние — lib/import.svelte: из поиска «назад» возвращает к тому же импорту.
  import './playlist-actions.css'
  import ImportHistory from './ImportHistory.svelte'
  import ImportChoice from './ImportChoice.svelte'
  import { offline } from '../lib/offline.svelte'
  import Cover from '../components/Cover.svelte'
  import EmptyState from '../components/EmptyState.svelte'
  import Icon from '../components/Icon.svelte'
  import SourceIcon from '../components/SourceIcon.svelte'
  import type { Track } from '../lib/api'
  import { api, errorText } from '../lib/api'
  import { saveImportReport } from '../lib/export-save'
  import { cascade } from '../lib/cascade'
  import { pop } from '../lib/motion'
  import { importScopeEpoch } from '../lib/import-scope'
  import { importJob } from '../lib/import.svelte'
  import { APPLE_MUSIC, IMPORT_PAGE, importPage, importSelection, importStep, manualQuery, progressShare, unreadCount, type ImportService, type ImportStep } from '../lib/import'
  import { receiptText } from '../lib/playlist-receipt'
  import { importCap } from '../lib/subscription'
  import { myQuotasOn, mySubscription } from '../lib/my-subscription.svelte'
  import { player } from '../player/player.svelte'
  import { library } from '../lib/library.svelte'
  import { toast } from '../lib/toast.svelte'
  import { tracksText } from '../lib/format'
  import { byId, serviceOf, type ServiceId } from '../lib/services'
  import { router } from '../app/router.svelte'
  import { search } from '../app/search.svelte'
  import { t, tn } from '../lib/i18n.svelte'

  const link = router.param ?? ''
  const appleURL=appleCollectionUrl(link)
  const external = appleURL ? null : catalogExternalLink(link)
  const blocked=blockedCatalogInput(link)
  if (!external && !blocked) void importJob.start(link)

  const appleEntry=appleFileSource(link) || !!appleURL
  const job = importJob
  const head = $derived(job.state.head)
  const summary = $derived(job.summary)
  const unread = $derived(unreadCount(job.state))
  const selection = $derived(job.running ? null : importSelection(job.state, job.keepRepeats))
  const uniqueCount = $derived(selection ? summary.matched - selection.repeats.size : null)
  let sourceOffset = $state(0)
  let missingOffset = $state(0)
  const sourcePage = $derived(importPage(summary.total, sourceOffset))
  const errorsPage = $derived(importPage(summary.missing.length, missingOffset))
  const missingTracks = $derived(summary.missing.slice(errorsPage.start, errorsPage.end).map(i => ({ index: i, track: job.state.tracks[i] })))
  let editing = $state<{ index: number; inErrors: boolean; revision: number }>()
  let exporting = $state(false)
  async function exportReport() {
    if (exporting) return
    exporting = true
    try { await saveImportReport(job.state) }
    finally { exporting = false }
  }
  let name = $state('')
  let refreshing = $state(false)
  let history = $state('')
  const saving = $derived(job.saving || refreshing)
  const editable = $derived(!job.running && !job.saved && !saving)

  const serviceName = (s: ImportService) => (s === APPLE_MUSIC ? 'Apple Music' : s === 'deezer' ? 'Deezer' : t(byId(s as ServiceId)?.name ?? ''))
  const foundText = (n: number, total: number) =>
    tn(n, ['Нашёлся {n} из {total}', 'Нашлось {n} из {total}', 'Нашлось {n} из {total}']).replace('{n}', String(n)).replace('{total}', String(total))

  function manual(track: Track) {
    search.query = manualQuery(track)
    router.go('search')
  }

  async function create() {
    if (!head || saving) return
    if (job.saved) return router.go('playlist', job.saved.id)
    const epoch = job.revision
    const scope = importScopeEpoch()
    refreshing = true
    try {
      if (!job.review) {
        await job.preview()
        sourceOffset = 0
        return
      }
      if (!job.review.added.length) return
      const p = await job.create(name.trim() || head.title)
      if (!p || job.revision !== epoch) return // предел бесплатного или черновик уже сменился
      const current = () => scope === importScopeEpoch()
      library.applyPlaylistReceipt(p, current)
      const refreshed = await library.refreshPlaylists(current, false)
      if (job.revision !== epoch) return
      toast.show(receiptText(job.capped ?? t('Плейлист «{name}» теперь в медиатеке', { name: p.name }), refreshed), job.capped ? 6000 : undefined)
    } catch (e) {
      if (job.revision === epoch) toast.show(errorText(e))
    } finally {
      refreshing = false
    }
  }

  /** Что показать в строке: найденная пара другого сервиса — её название, если оно другое. */
  function pairOf(step: ImportStep | null, src: Track): Track | null {
    return step?.status === 'found' && step.track && step.track.ref !== src.ref ? step.track : null
  }
</script>

{#snippet pages(page: ReturnType<typeof importPage>, change: (n: number) => void)}
  {#if page.total > IMPORT_PAGE}
    <div class="sum-top paging">
      <button class="btn playlist-btn ghost press" disabled={!page.start} onclick={() => { editing = undefined; change(page.start - IMPORT_PAGE) }}>{t('Назад')}</button>
      <small aria-live="polite">{t('{first}–{last} из {total}', { first:page.start + 1, last:page.end, total:page.total })}</small>
      <button class="btn playlist-btn ghost press" disabled={page.end >= page.total} onclick={() => { editing = undefined; change(page.end) }}>{t('Дальше')}</button>
    </div>
  {/if}
{/snippet}

{#snippet edit(i: number, inErrors: boolean)}
  {#if editable && job.state.steps[i] && job.state.steps[i]?.status !== 'kept'}
    {#if job.state.manual?.[i]}
      <button class="btn playlist-btn ghost press" onclick={() => { editing = undefined; job.choose(i, null, job.revision) }}>{t('Вернуть автовыбор')}</button>
    {/if}
    {#if !offline.on}
      <button class="btn playlist-btn small press" aria-expanded={editing?.index === i && editing.inErrors === inErrors}
        onclick={() => editing = editing?.index === i && editing.inErrors === inErrors ? undefined : { index:i, inErrors, revision:job.revision }}>{t('Выбрать версию')}</button>
    {/if}
  {/if}
{/snippet}

{#snippet choices(i: number, inErrors: boolean)}
  {#if editable && !offline.on && editing?.index === i && editing.inErrors === inErrors && editing.revision === job.revision}
    <ImportChoice source={job.state.tracks[i]} automatic={job.state.steps[i]?.track ?? null}
      close={() => editing = undefined} pick={track => { if (editing?.index === i) job.choose(i, track, editing.revision); editing = undefined }} />
  {/if}
{/snippet}

{#if blocked}
  <EmptyState icon="link" title={t('Не открылось')} text={t('Это не ссылка на плейлист или альбом')} />
{:else if external}
  {#if external.service === 'Deezer' && !external.url.includes('/artist/')}
    <AppleCatalogSearch provider="deezer" source={external.url} />
  {/if}
  <CatalogExternalCard link={external} />
{:else if job.recovered}
  <section class="sum">
    <strong>{job.recovered.head.title}</strong>
    <p>{t('Сохранён предыдущий список. Продолжить с места остановки?')}</p>
    {#if job.retryError}<p role="status">{job.retryError}</p>{/if}
    <div class="sum-top paging">
      <button class="btn playlist-btn primary press" disabled={job.running || offline.on} onclick={() => job.recover()}>{t('Продолжить импорт')}</button>
      <button class="btn playlist-btn ghost press" disabled={job.running || offline.on} onclick={() => job.start(link,true)}>{t('Начать заново')}</button>
    </div>
  </section>
{:else if job.error}
  <EmptyState icon="link" title={t('Не открылось')} text={job.error} />
  {#if appleEntry}
    <ApplePlaylistFile />
    {#if appleURL}<button class="btn playlist-btn ghost press" disabled={offline.on}
      onclick={()=>api.openUrl(appleURL!).catch(e=>toast.show(errorText(e)))}><Icon name="externalLink" size={16}/> {t('Открыть в {service}',{service:'Apple Music'})}</button>{/if}
  {/if}
  <div class="retry"><button class="btn playlist-btn press" disabled={offline.on} onclick={() => job.state.head && !summary.done ? job.resume() : importJob.start(link, true)}><Icon name="refresh" size={16} /> {t('Повторить')}</button></div>
{:else if !head}
  <div class="card skel-card" aria-label={t('Читаю список треков…')}>
    <div class="skel cov"></div>
    <div class="lines"><div class="skel l1"></div><div class="skel l2"></div></div>
  </div>
  <p class="hint">{t('Читаю список треков…')}</p>
{:else}
  <header class="card">
    <Cover url={head.cover_url} size={120} radius="var(--radius-l)" />
    <div class="info">
      <span class="kind">{#if head.service !== 'deezer'}<SourceIcon service={head.service} size={14} />{/if} {serviceName(head.service)} · {head.album ? t('Альбом') : t('Плейлист')}</span>
      {#if head.service === APPLE_MUSIC && !appleFileSource(head.source)}<small>{t('Из Apple Music переносится список. Для прослушивания Sonar ищет версии в твоих сервисах.')}</small>{/if}
      <h1 class="selectable" title={head.title}>{head.title}</h1>
      <small>{head.owner ? `${head.owner} · ` : ''}{tracksText(head.total)}</small>
    </div>
  </header>

  <section class="sum" aria-live="polite">
    <div class="sum-top">
      <b>{foundText(summary.matched, summary.total + unread)}</b>
      {#if job.running}
        <span class="muted">{t('Ищу пары в подключённых сервисах…')}</span>
        <button class="btn playlist-btn ghost press" onclick={() => importJob.stop()}>{t('Остановить')}</button>
      {:else if summary.missing.length}
        <span class="muted">{summary.missing.length} {tn(summary.missing.length, ['трек не нашёлся', 'трека не нашлись', 'треков не нашлись'])}</span>
      {/if}
    </div>
    <div class="bar"><span style:width="{progressShare(summary, unread) * 100}%" class:done={!job.running && summary.done && !unread && !head.partial}></span></div>
    {#if head.partial && !unread}
      <p class="hint" role="status">{t('Каталог вернул только часть списка. Точное число оставшихся треков неизвестно.')}</p>
    {/if}
    {#if unread}
      <p class="hint">{t('Удалось прочитать {read} из {total} ({service}).', { read: summary.total, total: head.total, service: serviceName(head.service) })}</p>
    {/if}
    {#if !job.running && !summary.done}
      {#if editable && !offline.on}<button class="btn playlist-btn ghost press" onclick={() => { editing = undefined; void job.resume() }}>{t('Продолжить')}</button>{/if}
      <p class="hint">{t('Поиск остановлен. Проверено {checked} из {total}.', { checked: summary.checked, total: summary.total })}</p>
    {/if}
    {#if uniqueCount !== null && uniqueCount < summary.matched}
      <p class="hint">{t('Уникальных треков — {n}.', { n: uniqueCount })}</p>
    {/if}
    {#if selection && selection.ambiguous.size}
      <p class="hint">{t('Проверь совпадения — {n}', { n: selection.ambiguous.size })}</p>
    {/if}
    {#if !job.saved && job.changed}<p role="status" class="hint">{t('Источник изменился. Проверь список перед импортом.')}</p>{/if}
    {#if job.checkpointError}<p role="status" class="hint">{t('Не удалось сохранить ход импорта. Не закрывай приложение до завершения.')}</p>{/if}
    {#if job.retryError}<p role="status" class="hint">{job.retryError}</p>{/if}
    {#if !job.running && summary.total}
      {#if editable && offline.on}<p class="hint">{t('Выйди из офлайна, чтобы продолжить поиск.')}</p>{/if}
      <div class="sum-top paging">
        {#if editable && !offline.on && summary.missing.length}
          <button class="btn playlist-btn ghost press" onclick={() => { editing = undefined; void job.retryMissing() }}>{t('Повторить для ненайденных')}</button>
        {/if}
        {#if selection && selection.repeats.size > selection.ambiguous.size && !job.saved}
          <button class="btn playlist-btn ghost press" disabled={!editable} onclick={() => job.toggleRepeats()}>
            {job.keepRepeats ? t('Убрать повторы из источника') : t('Оставить повторы из источника')}
          </button>
        {/if}
        <button class="btn playlist-btn ghost press" onclick={exportReport} disabled={exporting}>{t('Отчёт без личных данных (CSV)')}</button>
      </div>
    {/if}
  </section>

  {#if job.review && !job.saved}
    <p role="status">{job.review.added.length ? t('Будет добавлено треков — {n}', {n:job.review.added.length}) : t('Новых треков нет')}</p>
  {/if}
  {#if job.reviewIssue && !job.saved}<p role="status" class="hint">{job.reviewIssue}</p>{/if}
  <form class="save" onsubmit={(e) => (e.preventDefault(), create())}>
    {#if !job.review?.playlist}
    <input class="playlist-name" placeholder={head.title} bind:value={name} spellcheck="false" aria-label={t('Название')} disabled={!!job.saved} />
    {/if}
    <button type="submit" class="btn playlist-btn primary press" class:done={!!job.saved} disabled={saving || job.running || ((!summary.matched || !!job.reviewIssue || job.review?.added.length === 0) && !job.saved)}>
      {#key !!job.saved}
        <span class="lbl" in:pop={{ y: 4 }}>
          {#if job.saved}<Icon name="check" size={16} /> {t('Открыть плейлист')}{:else if !job.review}{t('Проверить список')}{:else}<Icon name="playlistAdd" size={16} /> {job.review.playlist ? t('Добавить в этот плейлист') : t('Создать плейлист')}{/if}
        </span>
      {/key}
    </button>
    {#if !job.running && !job.saved && selection?.tracks.length && (head.service === APPLE_MUSIC || appleFileSource(head.source))}
      <button type="button" class="btn playlist-btn ghost press" disabled={offline.on}
        onclick={() => {
          if (!selection || offline.on) return
          const tracks = selection.tracks.slice(0, importCap(selection.tracks.length, mySubscription(), myQuotasOn()))
          if (tracks.length) void player.playList(tracks, 0, 'search', head?.title)
        }}>
        <Icon name="play" size={16} /> {t('Слушать')}
      </button>
    {/if}
    {#if job.saved}
      <button type="button" class="btn playlist-btn ghost press" onclick={() => history = job.saved?.id ?? ''}>{t('История импорта')}</button>
    {/if}
  </form>
  {#if history}
    <ImportHistory id={history} onclose={() => history = ''} onundo={() => {
      history = ''
      job.saved = null
      job.review = null
    }} />
  {/if}

  {#if missingTracks.length && !job.running}
    <section class="block" in:pop={{ y: 8 }}>
      <h2>{t('Не нашлись')}</h2>
      {@render pages(errorsPage, n => missingOffset = n)}
      <div class="list" use:cascade={errorsPage.start}>
        {#each missingTracks as m (m.index)}
          <div class="row">
            <span class="num">{m.index + 1}</span>
            <Cover url={m.track.cover_url} size={40} />
            <div class="names">
              <span class="title selectable">{m.track.title}</span>
              <span class="artist selectable">{m.track.artist}</span>
            </div>
            {@render edit(m.index, true)}
            <button class="btn playlist-btn ghost press" onclick={() => manual(m.track)}><Icon name="search" size={14} /> {t('Искать вручную')}</button>
          </div>
          {@render choices(m.index, true)}
        {/each}
      </div>
    </section>
  {/if}

  <section class="block">
    <h2>{head.album ? t('Треки альбома') : t('Треки плейлиста')}</h2>
    {@render pages(sourcePage, n => sourceOffset = n)}
    <div class="list" use:cascade={head.source}>
      {#each job.state.tracks.slice(sourcePage.start,sourcePage.end) as tr, offset (sourcePage.start + offset)}
        {@const i = sourcePage.start + offset}
        {@const step = importStep(job.state,i)}
        {@const repeat = selection?.repeats.get(i)}
        {@const pair = pairOf(step, tr)}
        <div class="row" class:miss={step?.status === 'missing'}>
          <span class="num">{i + 1}</span>
          <Cover url={tr.cover_url} size={40} source={tr.ref} />
          <div class="names">
            <span class="title">{tr.title}</span>
            <span class="artist">{tr.artist}</span>
            {#if job.state.manual?.[i]}<small>{t('Выбрано вручную')}</small>{/if}
            {#if selection?.ambiguous.has(i)}
              <small>{t('Для разных треков выбрана одна версия. Проверь совпадение.')}</small>
            {:else if job.review && !job.saved && step?.track && (repeat === undefined || job.keepRepeats)}
              <small>{job.review.additions.has(i) ? t('Новые треки') : job.review.included.has(i) ? t('Уже в плейлисте') : t('Вне лимита переноса')}</small>
            {/if}
            {#if repeat !== undefined}<small>{t('Повтор строки {n}', { n:repeat + 1 })}</small>{/if}
          </div>
          <span class="state">
            {#key step?.status ?? 'wait'}
              <span class="st" in:pop={{ y: 4 }}>
                {#if !step}
                  {#if job.running}
                    <span class="dot" aria-label={t('Ищу…')}></span>
                  {:else}
                    {t('Не проверено')}
                  {/if}
                {:else if step.status === 'missing'}
                  <Icon name="x" size={15} /> {t('Не нашёлся')}
                {:else if pair}
                  {@const svc = serviceOf(pair.ref)}
                  {#if svc}<SourceIcon service={svc} size={14} />{/if}
                  <span class="pair" title={`${pair.artist} — ${pair.title}`}>{pair.artist} — {pair.title}</span>
                {:else}
                  <Icon name="check" size={15} /> {t('Как есть')}
                {/if}
              </span>
            {/key}
          </span>
          {@render edit(i, false)}
        </div>
        {@render choices(i, false)}
      {/each}
    </div>
  </section>
{/if}

<style>
  .card {
    display: flex;
    align-items: center;
    gap: 22px;
    margin-top: 22px;
    padding: 18px;
    border-radius: var(--radius-xl);
    background: linear-gradient(135deg, var(--plate), transparent);
    border: 1px solid var(--card-line);
    box-shadow: var(--sheen);
    animation: card-in var(--normal) var(--ease);
  }
  @keyframes card-in {
    from {
      opacity: 0;
      transform: translateY(8px) scale(0.98);
    }
  }
  .info {
    display: flex;
    flex-direction: column;
    gap: 4px;
    min-width: 0;
  }
  .kind {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-3);
  }
  h1 {
    margin: 0;
    font-family: var(--font-display);
    font-size: calc(var(--fs-h1) * var(--fs, 1));
    font-weight: 800;
    letter-spacing: -0.01em;
    overflow: hidden;
    white-space: nowrap;
    text-overflow: ellipsis;
  }
  small {
    font-size: calc(13px * var(--fs, 1));
    color: var(--text-2);
  }
  .sum {
    margin-top: 22px;
  }
  .sum-top {
    display: flex;
    align-items: center;
    gap: 12px;
    flex-wrap: wrap;
  }
  .sum-top b {
    font-family: var(--font-display);
    font-size: calc(20px * var(--fs, 1));
    font-weight: 800;
  }
  .muted {
    color: var(--text-3);
    font-size: calc(13px * var(--fs, 1));
  }
  .bar {
    height: 4px;
    margin-top: 12px;
    border-radius: 2px;
    background: var(--surface-3);
    overflow: hidden;
  }
  .bar span {
    display: block;
    height: 100%;
    border-radius: inherit;
    background: var(--accent);
    transition:
      width var(--normal) var(--ease),
      background var(--normal) var(--ease);
  }
  .bar span.done {
    background: var(--online);
  }
  .hint {
    margin: 12px 0 0;
    color: var(--text-3);
    font-size: calc(13px * var(--fs, 1));
  }
  .save {
    display: flex;
    gap: 8px;
    margin-top: 18px;
    max-width: 520px;
  }
  .lbl {
    display: inline-flex;
    align-items: center;
    gap: 6px;
  }
  .block {
    margin-top: 28px;
  }
  h2 {
    margin: 0 0 10px;
    font-size: calc(17px * var(--fs, 1));
    font-weight: 700;
  }
  .list {
    display: flex;
    flex-direction: column;
    gap: 2px;
  }
  .row {
    display: flex;
    align-items: center;
    gap: 12px;
    padding: 6px 10px;
    border-radius: var(--radius-m);
    transition:
      background var(--fast) var(--ease),
      opacity var(--normal) var(--ease);
  }
  .row,.save { flex-wrap:wrap }
  .row .names { flex:1 1 160px }
  .row .playlist-btn,.paging .playlist-btn,.save .playlist-btn { white-space:normal; height:auto; min-height:36px; max-width:100%; padding-block:6px }
  .save input { flex:1 1 170px }
  .paging { gap:6px; margin-block:8px }
  .row .state { flex:1 1 150px }
  .row:hover {
    background: var(--hover);
  }
  .row.miss .state {
    color: var(--text-2);
  }
  .num {
    min-width: 3.2em;
    text-align: right;
    color: var(--text-3);
    font-size: calc(12px * var(--fs, 1));
    font-variant-numeric: tabular-nums;
  }
  .names {
    flex: 1;
    display: flex;
    flex-direction: column;
    min-width: 0;
  }
  .title,
  .artist {
    overflow: hidden;
    white-space: nowrap;
    text-overflow: ellipsis;
  }
  .title {
    font-size: calc(14px * var(--fs, 1));
  }
  .artist {
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-2);
  }
  .state {
    display: flex;
    justify-content: flex-end;
    width: 38%;
    min-width: 0;
    color: var(--text-3);
    font-size: calc(12px * var(--fs, 1));
  }
  .st {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    min-width: 0;
  }
  .pair {
    overflow: hidden;
    white-space: nowrap;
    text-overflow: ellipsis;
    color: var(--text-2);
  }
  .dot {
    width: 8px;
    height: 8px;
    border-radius: 50%;
    background: var(--text-3);
    animation: breathe 1.1s var(--ease) infinite alternate;
  }
  @media (prefers-reduced-motion: reduce) {
    .dot { animation: none; }
  }
  @keyframes breathe {
    from {
      opacity: 0.25;
      transform: scale(0.8);
    }
  }
  .retry {
    display: flex;
    justify-content: center;
  }
  .skel-card .cov {
    width: 120px;
    height: 120px;
    border-radius: var(--radius-l);
  }
  .lines {
    flex: 1;
    display: grid;
    gap: 10px;
  }
  .l1 {
    width: 60%;
    height: 20px;
    border-radius: 8px;
  }
  .l2 {
    width: 35%;
    height: 14px;
    border-radius: 8px;
  }
</style>
