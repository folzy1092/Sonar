<script lang="ts">
  import { onMount } from 'svelte'
  import ListeningDetails from './ListeningDetails.svelte'
  import ListeningCorrection from './ListeningCorrection.svelte'
  import Card from '../../components/settings/Card.svelte'
  import Choice from '../../components/settings/Choice.svelte'
  import IconButton from '../../components/IconButton.svelte'
  import SonarSelect from '../../components/SonarSelect.svelte'
  import { api } from '../../lib/api'
  import { t, lang } from '../../lib/i18n.svelte'
  import { library } from '../../lib/library.svelte'
  import { importStamp } from '../../lib/save-mine.svelte'
  import { captureLibraryScope } from '../../lib/library-scope'
  import { onImportScopeChange } from '../../lib/import-scope'
  import { settings } from '../../lib/settings.svelte'
  import { freeName } from '../../lib/playlist-copy'
  import { canCreatePlaylist, FREE_LIMITS } from '../../lib/subscription'
  import { myQuotasOn, mySubscription } from '../../lib/my-subscription.svelte'
  import { FREE_ROWS } from '../../lib/playlist-compare'
  import { formatTime } from '../../player/player.svelte'
  import { calendar, DAY, dayIn, monthOf, period, readHistory, timeline, type Listen } from '../../lib/listening-history'

  let { onupdate }: { onupdate: () => void } = $props()
  let editing = $state<number | null>(null)
  let rows = $state.raw<Listen[]>()
  let error = $state(false)
  let busy = $state(false)
  let saved = $state('')
  let notice = $state('')
  let visible = $state(20)
  let visibleReturns = $state(6)
  let length = $state(30)
  let selected = $state<number | null>(null)
  let zone = $state('device')
  let device = $state(Intl.DateTimeFormat().resolvedOptions().timeZone)
  let now = $state(Date.now())
  const activeZone = $derived(zone === 'device' ? device : zone)
  const zones = $derived([
    { id: 'device', label: t('Время устройства'), hint: device },
    { id: 'UTC', label: 'UTC' },
    ...Intl.supportedValuesOf('timeZone').filter(id => id !== 'UTC').map(id => ({ id, label: id.replaceAll('_', ' ') })),
  ])
  const today = $derived(dayIn(activeZone)(now))
  const day = $derived(selected ?? today)
  const month = $derived(calendar(day))
  const data = $derived(timeline(rows ?? [], activeZone))
  const sessions = $derived(data.days.get(day) ?? [])
  const current = $derived(period(data, day, length))
  const previous = $derived(period(data, day - length, length))
  const dateFmt = $derived(new Intl.DateTimeFormat(lang(), { dateStyle: 'medium', timeZone: 'UTC' }))
  const timeFmt = $derived(new Intl.DateTimeFormat(lang(), { hour:'2-digit', minute:'2-digit', second:'2-digit', hourCycle:'h23', timeZone: activeZone }))
  const date = (d: number) => dateFmt.format(d * DAY)
  const name = (r: Listen) => r.title || t('Неизвестный трек')
  const artist = (r: Listen) => r.artist || r.artists.join(', ') || t('Неизвестный исполнитель')
  const saveReason = $derived.by(() => {
    if (myQuotasOn() && current.returns.length > FREE_ROWS) return t('В новый плейлист помещается до {n} треков', { n: FREE_ROWS })
    if (!canCreatePlaylist(library.playlists.length, mySubscription(), myQuotasOn())) return t('Без Sonar Deep до {n} своих плейлистов', { n: FREE_LIMITS.playlists })
    return ''
  })

  let mounted = false
  let generation = 0
  async function load() {
    editing = null
    const version = ++generation
    const stamp = importStamp()
    const valid = captureLibraryScope()
    const active = () => mounted && valid() && version === generation && stamp === importStamp()
    error = false
    try {
      const all = await readHistory((after, through) => api.listeningPage(stamp, after, through), active)
      if (all && active()) rows = all
    } catch {
      if (active()) error = true
    }
  }

  onMount(() => {
    mounted = true
    void load()
    const changed = onImportScopeChange(() => {
      generation++
      rows = undefined
      busy = false
      error = true
      filter(null)
    })
    const refreshDate = () => {
      now = Date.now()
      device = Intl.DateTimeFormat().resolvedOptions().timeZone
    }
    const timer = setInterval(refreshDate, 60_000)
    window.addEventListener('focus', refreshDate)
    return () => {
      mounted = false
      changed()
      clearInterval(timer)
      window.removeEventListener('focus', refreshDate)
    }
  })

  function filter(d: number | null) {
    editing = null
    selected = d
    visible = 20
    visibleReturns = 6
    notice = ''
    saved = ''
  }

  function commit(row: Listen) {
    if (!mounted || !rows?.some(r => r.id === row.id && r.ref === row.ref && r.played_at === row.played_at)) return
    generation++
    rows = rows.map(r => r.id === row.id ? row : r)
    editing = null
    onupdate()
  }

  async function save() {
    if (!current.returns.length || busy || saveReason || !library.roomForPlaylist()) return
    const valid = captureLibraryScope()
    const stamp = importStamp()
    const active = () => mounted && valid() && stamp === importStamp()
    const ids = current.returns.map(e => e.row.ref)
    const title = freeName(t('Возвращения') + ' · ' + date(day), library.playlists.map(p => p.name))
    busy = true
    notice = ''
    try {
      const id = await api.saveReturns(stamp, title, ids)
      if (!active()) return
      await Promise.all([settings.reload(), library.refreshPlaylists(active)])
      if (active() && current.returns.map(e => e.row.ref).join('\n') === ids.join('\n')) saved = id
    } catch {
      if (active()) notice = t('Не удалось выполнить операцию')
    } finally {
      if (active()) busy = false
    }
  }
</script>

<div class="listening" data-local-menu="listening">
  <Card title={t('Календарь')}>
    {#snippet action()}<IconButton icon="refresh" label={t('список::Обновить')} onclick={() => { void load(); onupdate() }} />{/snippet}
    {#if error}
      <p role="alert">{t('Не удалось выполнить операцию')}</p>
    {:else if !rows}
      <div class="skel pending"></div>
    {:else}
      <div class="zone">
        <SonarSelect label={t('Часовой пояс')} value={zone} options={zones} name="listening-zone"
          onchange={v => { zone = v; filter(selected) }} />
      </div>
      <div class="overview">
        <div class="calendar">
          <div class="month">
            <IconButton icon="chevronLeft" label={t('Предыдущий месяц')} onclick={() => filter(monthOf(day,-1))} />
            <b>{new Date(month.start * DAY).toLocaleDateString(lang(), { month:'long', year:'numeric', timeZone:'UTC' })}</b>
            <IconButton icon="chevronRight" label={t('Следующий месяц')} disabled={monthOf(day,1) > today} onclick={() => filter(monthOf(day,1))} />
          </div>
          <div class="days">
            {#each ['Пн','Вт','Ср','Чт','Пт','Сб','Вс'] as weekday}<span>{t(weekday)}</span>{/each}
            {#each Array(month.blank) as _}<i></i>{/each}
            {#each month.days as d, i (d)}
              {@const slots = data.days.get(d)}
              {@const duration = slots?.reduce((sum, s) => sum + s.ms, 0) ?? 0}
              {@const title = date(d) + ' · ' + (duration ? formatTime(duration) : t('За этот день нет прослушиваний'))}
              <button aria-label={title} {title} disabled={d > today} data-day={d} class:filled={!!duration}
                aria-pressed={d === day} onclick={() => filter(d === selected ? null : d)}>{i+1}</button>
            {/each}
          </div>
          {#if selected !== null}<button class="playlist-btn small" onclick={() => filter(null)}>{t('Сбросить')}</button>{/if}
        </div>
        <div class="timeline">
          <b>{date(day)} · {formatTime(sessions.reduce((sum, s) => sum + s.ms, 0))}</b>
          {#if !sessions.length}
            <p>{t('За этот день нет прослушиваний')}</p>
          {:else}
            <p>{t('Время указано примерно')}. {t('Новая сессия начинается после паузы от 30 минут.')}</p>
            {#each sessions.slice(0, visible) as session, i}
              <div class="session">
                <strong>{t('Сессия')} {i+1} · {formatTime(session.ms)}</strong>
                {#each session.segments.slice(0, visible) as segment}
                  {@const row = segment.entry.row}
                  <div class="entry">
                    <time>{timeFmt.format(segment.from)}</time>
                    <div>{name(row)}<small>{artist(row)}</small>
                      {#if row.excluded}<small>{t('Исключено из рекомендаций')}</small>{/if}
                      {#if row.original_ms && row.original_ms !== row.listened_ms}<small>{t('Исправлено на этом устройстве')}</small>{/if}
                      {#if segment.overlap}<small class="overlap">{t('Треки звучали одновременно')}</small>{/if}
                    </div>
                    <time>{formatTime(segment.to - segment.from)}</time>
                    <IconButton icon="pencil" size={16} label={t('Изменить прослушивание') + ' · ' + name(row)}
                      toggle active={editing === row.id} onclick={() => editing = editing === row.id ? null : row.id} />
                  </div>
                  {#if editing === row.id}
                    {#key row.id}
                      <ListeningCorrection {row} oncancel={() => editing = null} oncommit={commit} />
                    {/key}
                  {/if}
                {/each}
              </div>
            {/each}
            {#if sessions.length > visible || sessions.some(s => s.segments.length > visible)}
              <button class="playlist-btn small" onclick={() => visible += 20}>{t('Показать ещё')}</button>
            {/if}
          {/if}
        </div>
      </div>
    {/if}
  </Card>

  {#if rows && !error}
    <Card>
      <Choice title={t('Сравнение периодов')} hint={t('Первое прослушивание определено по истории на этом устройстве.')}
        value={length} onchange={v => { length = v; filter(selected) }}
        options={[{ id: 7, label: t('7 дней') },{ id: 30, label: t('30 дней') },{ id: 90, label: t('90 дней') }]} />
      <div class="periods">
        {#each [previous, current] as span}
          <div class="period">
            <b>{date(span.start)} – {date(span.end)}</b>
            <div class="metric">{t('Прослушиваний')}<strong>{span.count}</strong></div>
            {#if span.count}
              <div class="metric">{t('Новые артисты')}<strong>{span.newArtists}</strong></div>
              <div class="metric">{t('Повторы')}<strong>{span.repeats}</strong></div>
              <div class="metric">{t('Доля уникальных треков')}<strong>{span.diversity}%</strong></div>
            {:else}
              <p>{t('За этот период нет прослушиваний')}</p>
            {/if}
          </div>
        {/each}
      </div>
    </Card>

    <Card title={t('Возвращения')} hint={t('Треки, которые ты снова слушаешь после перерыва от 30 дней.')}>
      {#each current.returns.slice(0, visibleReturns) as entry (entry.row.ref)}
        <div class="entry returning">
          <div>{name(entry.row)}<small>{artist(entry.row)}</small></div>
          <small>{date(entry.previous!)} → {date(entry.day)}</small>
        </div>
      {:else}
        <p>{t('Ничего не нашлось')}</p>
      {/each}
      {#if current.returns.length > visibleReturns}
        <button class="playlist-btn small" onclick={() => visibleReturns += 12}>{t('Показать ещё')}</button>
      {/if}
      {#if current.returns.length}
        {#if saved}
          <p role="status">{t('Личный плейлист создан')}</p>
        {:else}
          <button class="playlist-btn primary save" disabled={busy || !!saveReason} onclick={save}>{t('Создать личный плейлист')} · {current.returns.length}</button>
          {#if notice || saveReason}<p role="status">{notice || saveReason}</p>{/if}
        {/if}
      {/if}
    </Card>

    {#if current.count}
      {#key activeZone + ':' + current.start + ':' + current.end}
        <ListeningDetails span={current} {data} zone={activeZone} {date} />
      {/key}
    {/if}
  {/if}
</div>

<style>
  @import '../playlist-actions.css';
  .listening { font-size: calc(13px * var(--fs, 1)); font-variant-numeric: tabular-nums; margin-block: var(--sp-4); }
  .pending { height: 185px }
  .zone :global([role='listbox']) { max-height: min(34vh, 18rem); overflow-y: auto; overscroll-behavior: contain }
  .overview, .periods { display: grid; gap: var(--sp-4); grid-template-columns: repeat(auto-fit,minmax(min(100%,18em),1fr)); align-items: start; padding: var(--sp-3) }
  .month, .metric, .entry { display: flex; align-items: center; gap: var(--sp-2); justify-content: space-between; padding-block: var(--sp-1) }
  .calendar { text-align: center }
  .days { display: grid; grid-template-columns: repeat(7, minmax(0, 1fr)); gap: 2px; margin-bottom: var(--sp-2) }
  .days span { padding-block: var(--sp-2); color: var(--text-3); font-size: .9em }
  .days button { position: relative; min-height: max(32px,2.45em); border-radius: var(--radius-s); color: var(--text-2) }
  .days button.filled { background: var(--plate); color: var(--text); font-weight: 700 }
  .filled::after { content:''; position:absolute; inset:auto auto 2px 50%; transform:translateX(-50%); width:4px; height:4px; border-radius:50%; background:currentColor }
  .days button:hover:not(:disabled) { background: var(--hover) }
  .days button[aria-pressed=true] { background: var(--accent); color: var(--accent-ink) }
  .days button:disabled { opacity: .3; cursor: default }
  .period { padding: var(--sp-3); border-radius: var(--radius-m); background: var(--plate) }
  .period b { display: block; margin-bottom: var(--sp-2) }
  .metric, p, small, time { color: var(--text-2) }
  p { margin: var(--sp-2) 0; line-height: 1.45 }
  .session { margin-top: var(--sp-3) }
  .session strong, .metric strong { color: var(--text) }
  .entry > div { flex: 1; overflow-wrap: anywhere }
  small { display: block; font-size: .92em }
  .returning { flex-wrap: wrap }
  .returning > div { flex: 1 1 11em }
  .overlap { color: var(--accent) }
  .save { height:auto; min-height: 38px; max-width:100%; white-space: normal; margin-top: var(--sp-2) }
</style>
