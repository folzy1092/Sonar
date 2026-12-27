<script lang="ts">
  import { onMount, untrack } from 'svelte'
  import './playlist-actions.css'
  import IconButton from '../components/IconButton.svelte'
  import Choice from '../components/settings/Choice.svelte'
  import { api, type Track } from '../lib/api'
  import { account } from '../lib/account.svelte'
  import { batchBytes, bytesText, type Quality } from '../lib/downloads-core'
  import { downloads } from '../lib/downloads.svelte'
  import { tracksText } from '../lib/format'
  import { t } from '../lib/i18n.svelte'
  import { onImportScopeChange } from '../lib/import-scope'
  import { library } from '../lib/library.svelte'
  import { applyRow, batchIdentity, batchRows, previewRow, retryable, sources,
    type BatchAction, type BatchRow, type BatchState } from '../lib/library-batch'
  import { myQuotasOn } from '../lib/my-subscription.svelte'
  import { offline } from '../lib/offline.svelte'
  import { settings } from '../lib/settings.svelte'
  import { MOOD_KEYS, moodLabel, type MoodKey } from '../lib/track-moods'
  import { sourceName, sourceValue, type SourceChoice } from '../lib/track-source'
  import { player } from '../player/player.svelte'

  let { tracks, excluded, repair=false, onclose }: { tracks:Track[]; excluded:number; repair?:boolean; onclose:()=>void } = $props()
  const uid = $props.id()
  let dialog: HTMLDialogElement
  const identity = $derived(JSON.stringify([account.server,account.user?.id,account.sessionGeneration,
    settings.verifiedProfileStamp(),library.version,myQuotasOn(),excluded,batchIdentity(tracks)]))
  const stamp = untrack(() => identity)
  let mounted = true
  let busy = $state<'read'|'write'|null>(null)
  let checked = $state(false)
  let finished = $state(false)
  let confirmDrop = $state(false)
  let count = $state(0)
  let limit = $state(50)
  let mode = $state<'add'|'remove'|'source'|'save'|'drop'>('add')
  let mood = $state<MoodKey>('run')
  let source = $state<SourceChoice>('auto')
  let size = $state('')
  let rows = $state.raw<BatchRow[]>(untrack(() => batchRows(tracks)))
  const action:BatchAction = $derived(repair ? {kind:'repair'} : mode === 'add' || mode === 'remove' ? {kind:'tag',tag:mood,add:mode==='add'} :
    mode === 'source' ? {kind:'source',target:sourceValue(source)} : {kind:mode})
  const title = $derived(repair ? t('Подобрать другой источник') : mode === 'source' ? t('Играть из: {service}',{service:sourceName(source)}) :
    mode === 'add' || mode === 'remove' ? (mode === 'add'?t('Добавить тег'):t('Снять тег')) + ' · ' + moodLabel(mood) :
    mode === 'save' ? t('Скачать') : t('Удалить из скачанного'))
  const noNetwork = $derived(offline.on && (repair || mode === 'source' || mode === 'save'))
  const current = () => mounted && stamp === identity
  const states = $derived(rows.map(row=>stateOf(row)))
  const ready = $derived(states.filter(s=>s==='ready').length)
  const failed = $derived(states.filter(retryable).length)
  const done = $derived(states.filter(s=>s==='done').length)

  function stateOf(row:BatchRow):BatchState {
    if (row.state !== 'queued') return row.state
    const actual = downloads.stateOf(row.track.ref)
    if (actual === 'failed' || actual === 'unsupported') return 'failed'
    return actual === 'done' ? 'done' : 'queued'
  }

  function label(state:BatchState, row:BatchRow) {
    if (repair && row.target && (state==='done' || state==='ready'))
      return sourceName((row.before ?? 'auto') as SourceChoice) + ' → ' + sourceName(row.target) + (state==='done'?' · '+t('Готово'):'')
    switch (state) {
      case 'ready': return title
      case 'same': return t('Без изменений')
      case 'failed': return t('Не получилось')
      case 'changed': return t('Данные изменились. Проверь список ещё раз.')
      case 'missing': return t('Нет подходящей записи')
      case 'done': return t('Готово')
      case 'queued': return t('В очереди')
    }
  }

  function reset() {
    checked = finished = confirmDrop = false
    size = ''
    rows = batchRows(tracks)
    limit = 50
  }

  async function process(write:boolean, retry=false) {
    if (busy || !current() || noNetwork || write && (!checked || finished)) return
    if (write && mode==='drop' && !confirmDrop) { confirmDrop = true; return }
    busy = write ? 'write' : 'read'
    count = 0
    const next = [...rows]
    const task = action
    for (const [i,row] of next.entries()) {
      if (!current()) return
      count = i+1
      if (retry && !retryable(stateOf(row)) || write && row.state !== 'ready') continue
      if (task.kind==='save' && ['queued','active'].includes(downloads.stateOf(row.track.ref)??'')) {
        next[i] = {...row,state:'queued'}
        continue
      }
      if (noNetwork) { next[i] = {...row,state:'failed'}; continue }
      try {
        if (write) {
          const state = await applyRow(api,row,task,()=>current() && !noNetwork)
          next[i] = {...row,state}
          if (!current()) return
          if (state==='done' && task.kind==='source' && player.current?.ref===row.track.ref)
            void player.sourceChanged(row.track.ref)
          if (state==='done' && (task.kind==='save' || task.kind==='drop'))
            downloads.reconcileFile(row.track.ref,task.kind==='save')
        } else {
          next[i] = await previewRow(api,row,task)
        }
      } catch { next[i] = {...row,state:'failed'} }
    }
    if (!current()) return
    if (!write && task.kind==='save') {
      const quality = await api.getSetting<Quality>('audio.quality').catch(()=>null)
      if (!current()) return
      const free = await api.diskFree().catch(()=>null)
      if (!current()) return
      const bytes = batchBytes(next.filter(row=>row.state==='ready').map(row=>row.track),quality??'max')
      size = bytes ? '~'+bytesText(bytes)+(free==null?'':' · '+t('свободно {n}',{n:bytesText(free)})) : ''
    }
    rows = next
    busy = null
    checked = true
    finished = write
    confirmDrop = false
  }

  $effect(() => { if (stamp !== identity) onclose() })
  onMount(() => {
    const modal = dialog
    const stop = onImportScopeChange(onclose)
    modal.showModal()
    return () => { mounted = false; stop(); modal.close() }
  })
</script>

<dialog closedby="any" class="playlist-dialog" bind:this={dialog} aria-labelledby={uid}
  oncancel={event=>{ event.preventDefault(); onclose() }} onkeydown={event=>event.stopPropagation()}>
  <header>
    <h2 id={uid}>{repair?t('Недоступные ссылки: {n}',{n:rows.length}):t('Изменить выбранные треки')}</h2>
    <IconButton icon="x" label={t('Закрыть')} onclick={onclose}/>
  </header>
  <div class="body">
    <p>{tracksText(tracks.length)} · {t('Повторы одной записи изменятся вместе.')}</p>
    {#if excluded}<p>{t('За лимитом этого плейлиста')} · {tracksText(excluded)}</p>{/if}
    {#if repair}
      <p>{t('Ссылка останется прежней. Проверим новый источник при воспроизведении.')}</p>
    {:else if !checked && !busy}
      <Choice wide title={t('Изменить')} value={mode} onchange={value=>mode=value} options={[
        {id:'add', label:t('Добавить тег')},{id:'remove',label:t('Снять тег')},
        {id:'source',label:t('Играть из')},{id:'save',label:t('Скачать')},{id:'drop',label:t('Удалить из скачанного')}
      ]}/>
      {#if action.kind==='tag'}
        <Choice wide title={t('Настроение трека')} value={mood} onchange={value=>mood=value}
          options={MOOD_KEYS.map(id=>({id,label:moodLabel(id)}))}/>
      {:else if mode==='source'}
        <Choice wide title={t('Источник')} value={source} onchange={value=>source=value}
          options={[{id:'auto',label:t('Авто')},...sources.map(s=>({id:s.id,label:sourceName(s.id)}))]}/>
      {/if}
    {:else}
      <b>{title}</b>
    {/if}
    {#if noNetwork}<p>{t('Офлайн')}</p>{/if}
    {#if checked}
      <ol>
        {#each rows.slice(0,limit) as row,i (row.track.ref)}
          <li>
            <div><b>{row.track.title}{row.count>1?' × '+row.count:''}</b><small>{row.track.artist}</small></div>
            <span>{label(states[i],row)}</span>
          </li>
        {/each}
      </ol>
      {#if limit<rows.length}<button class="playlist-btn ghost press" onclick={()=>limit+=50}>{t('Показать ещё')}</button>{/if}
    {/if}
  </div>
  <footer>
    {#if busy}
      <span role="status">{busy==='read'?t('Проверяю…'):t('Сохраняю…')} {count}/{rows.length}</span>
      <button class="playlist-btn press" onclick={onclose}>{t('Отмена')}</button>
    {:else if !checked}
      <button class="playlist-btn primary press" disabled={noNetwork || !rows.length} onclick={()=>process(false)}>{repair?t('Подобрать другой источник'):t('Проверить список')}</button>
    {:else}
      <span role="status">
        {#if !finished}{t('К изменению: {n}',{n:ready})}{size?' · '+size:''}{/if}
        {#if finished || failed || done}<small>{t('Готово: {done} · Ошибок: {failed}',{done,failed})}</small>{/if}
        {#if confirmDrop}<small>{t('Без сети эти треки могут стать недоступны.')}</small>{/if}
      </span>
      {#if !repair}<button class="playlist-btn ghost press" onclick={reset}>{t('Изменить')}</button>{/if}
      {#if !finished && ready}
        <button class="playlist-btn primary press" disabled={noNetwork} onclick={()=>process(true)}>{confirmDrop?t('Удалить'):t('Применить')}</button>
      {:else if failed}
        <button class="playlist-btn primary press" disabled={noNetwork} onclick={()=>process(false,true)}>{t('Повторить ошибки')}</button>
      {:else}
        <button class="playlist-btn primary press" onclick={onclose}>{t('Готово')}</button>
      {/if}
    {/if}
  </footer>
</dialog>

<style>
  header,footer,li { display:flex; align-items:center; gap:10px; justify-content:space-between }
  header { padding:14px 20px 8px }
  h2 {margin:0; font-size:calc(19px * var(--fs,1))}
  .body {min-height:0; overflow-y:auto; overscroll-behavior:contain; padding:4px 20px 14px}
  .body :global(.seg button) {white-space:normal; min-height:32px; height:auto; padding-block:5px}
  p,small {color:var(--text-2); margin:4px 0}
  small {display:block}
  ol {padding:0; margin:8px 0}
  li {padding:8px 0; border-top:1px solid var(--card-line)}
  li div,footer span { flex:1 1 140px; min-width:0 }
  li span {max-width:52%; text-align:end}
  footer {padding:12px 20px 16px; border-top:1px solid var(--card-line); flex-wrap:wrap; justify-content:flex-end}
  footer .playlist-btn {height:auto; min-height:38px; padding-block:6px; white-space:normal}
  @media (max-height:480px) {
    dialog[open] {display:block; overflow-y:auto}
    .body {overflow:visible}
  }
</style>
