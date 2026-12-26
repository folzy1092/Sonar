<script lang="ts">
  import { untrack } from 'svelte'
  import Card from '../../components/settings/Card.svelte'
  import Switch from '../../components/settings/Switch.svelte'
  import SonarSelect from '../../components/SonarSelect.svelte'
  import { api } from '../../lib/api'
  import { t, lang, type Lang, LANGS, dictionary } from '../../lib/i18n.svelte'
  import { importStamp } from '../../lib/save-mine.svelte'
  import { captureLibraryScope } from '../../lib/library-scope'
  import { formatTime } from '../../player/player.svelte'
  import { collaborators, links, highlights, listeningExport, type ListeningPeriod } from '../../lib/listening-details'
  import type { Timeline } from '../../lib/listening-history'

  let { span, data, zone, date }: {
    span: ListeningPeriod; data: Timeline; zone: string; date: (day:number) => string
  } = $props()
  const nodes = $derived(collaborators(span.entries))
  let selected = $state('')
  const focus = $derived(nodes.find(n => n.key === selected) ?? nodes[0])
  const neighbors = $derived(links(nodes,focus))
  const summary = $derived(highlights(data,span))
  let limit = $state(8)

  let expanded = $state(false)
  let names = $state(false)
  let times = $state(false)
  let language = $state<Lang>(untrack(lang))
  let saving = $state(false)
  let message = $state('')
  const languages = LANGS.map(id => ({ id, label: new Intl.DisplayNames(id, {type:'language'}).of(id) ?? id }))
  const translated = (s:string) => language === 'ru' ? s : dictionary(language)[s] ?? dictionary('en')[s] ?? s
  const content = $derived(expanded ? listeningExport(span,zone,language,names,times,translated) : null)
  let snapshot = $state.raw<typeof content>(null)

  async function save() {
    if (!content || saving || !span.count) return
    const valid = captureLibraryScope()
    const stamp = importStamp()
    snapshot = content
    saving = true
    message = ''
    try {
      const result = await api.saveListeningExport(stamp,t('Экспорт истории'),JSON.stringify(content,null,2))
      if (result && valid() && stamp === importStamp()) message = t('Файл сохранён и проверен')
    } catch {
      if (valid() && stamp === importStamp()) message = t('Не удалось выполнить операцию')
    } finally {
      saving = false
    }
  }
</script>

<Card title={t('Ретроспектива')} hint={date(span.start) + ' – ' + date(span.end)}>
  <div class="recap">
    <div>
      <small>{t('Длительность')}</small>
      <b>{formatTime(span.ms)}</b>
    </div>
    {#if summary.busiest}
      <div>
        <small>{t('Самый активный день')}</small>
        <b>{date(summary.busiest.day)}</b>
        <small>{formatTime(summary.busiest.ms)}</small>
      </div>
    {/if}
    {#if summary.top}
      <div>
        <small>{t('Чаще всего звучал')}</small>
        <b>{summary.top.row.title || t('Неизвестный трек')}</b>
        <small>{summary.top.row.artist} · {summary.top.plays}×</small>
      </div>
    {/if}
  </div>
</Card>

<Card title={t('Музыкальные связи')} hint={t('Учитываем только треки, у которых указаны соавторы.')}>
  <div class="links">
    {#if focus}
      <SonarSelect label={t('Артист')} value={focus.key} options={nodes.map(n => ({id:n.key,label:n.name}))}
        name="listening-artist" onchange={v => { selected = v; limit = 8 }} />
      <div class="tree">
        {#each neighbors.slice(0,limit) as neighbor (focus.key + ':' + neighbor.key)}
          <details>
            <summary>
              <b>{neighbor.name}</b>
              <small>{t('Общие треки')} · {neighbor.shared.length}</small>
            </summary>
            {#each neighbor.shared as row (row.ref)}
              <p>{row.title || t('Неизвестный трек')}<small>{row.artists.join(', ')}</small></p>
            {/each}
          </details>
        {/each}
        {#if neighbors.length > limit}<button class="playlist-btn small" onclick={() => limit += 16}>{t('Показать ещё')}</button>{/if}
      </div>
    {:else}
      <p>{t('Нет данных о совместных треках')}</p>
    {/if}
  </div>
</Card>

<Card title={t('Экспорт истории')}>
  <details class="export" bind:open={expanded}>
    <summary><b>{t('Предпросмотр файла')}</b><small>{date(span.start)} – {date(span.end)} · {zone}</small></summary>
    {#if content}
      <SonarSelect label={t('Язык файла')} value={language} options={languages} onchange={v => language = v} name="history-language" />
      <p>{t('Даты и длительность входят в файл всегда. Остальные поля выбираешь ты.')}</p>
      <Switch title={t('Названия и артисты')} on={names} onchange={v => names = v} />
      <Switch title={t('Точное время начала')} on={times} onchange={v => times = v} />
      <div class="preview">
        <b>Sonar.json · {t('Прослушиваний')} · {content.rows.length}</b>
        {#each content.rows.slice(0,3) as row}
          <p>{row.day} · {formatTime(row.listened_ms)}
            {#if row.title || row.artist}<small>{row.title} · {row.artist}</small>{/if}
            {#if row.started_at}<small>{row.started_at}</small>{/if}
          </p>
        {/each}
      </div>
      <button class="playlist-btn primary" disabled={saving || !span.count} onclick={save}>{t('Сохранить JSON')}</button>
      {#if message && content === snapshot}<p role="status">{message}</p>{/if}
    {/if}
  </details>
</Card>

<style>
  @import '../playlist-actions.css';
  .recap { display: grid; grid-template-columns: repeat(auto-fit,minmax(min(100%,12em),1fr)); gap: var(--sp-3); padding: var(--sp-3) }
  .recap > div, .preview { padding: var(--sp-3); background: var(--plate); border-radius: var(--radius-m); overflow-wrap:anywhere }
  .recap b { font: 650 1.2em / 1.3 var(--font-display) }
  .links :global([role='listbox']) { max-height:min(34vh,18rem); overflow-y:auto; overscroll-behavior:contain }
  .tree { margin: 0 var(--sp-3) var(--sp-2); padding-left: var(--sp-4); border-left: 1px solid var(--border-strong) }
  .tree details { position:relative }
  .tree details::before { content:''; position:absolute; height:1px; background:var(--border-strong); width:var(--sp-4); left:calc(0px - var(--sp-4)); top:1.25em }
  summary { cursor:pointer; padding:var(--sp-2); border-radius:var(--radius-s); overflow-wrap:anywhere }
  summary:hover { background:var(--hover) }
  summary small { display:inline; margin-inline-start:var(--sp-2) }
  p { margin: var(--sp-2); line-height:1.45; overflow-wrap:anywhere }
  small { display:block; color:var(--text-2); font-size:.94em }
  .preview { margin-block:var(--sp-3) }
  .export { padding: var(--sp-2) }
</style>
