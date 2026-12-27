<script lang="ts">
  import { onMount, untrack } from 'svelte'
  import IconButton from '../components/IconButton.svelte'
  import { account } from '../lib/account.svelte'
  import { t } from '../lib/i18n.svelte'
  import { onImportScopeChange } from '../lib/import-scope'
  import { settings } from '../lib/settings.svelte'
  import '../pages/playlist-actions.css'
  import { formatTime, player } from './player.svelte'
  import { TrackBookmarks, momentAction, workOf, type Moment } from './track-bookmarks'

  let { onclose }: {onclose:()=>void} = $props()
  const uid = $props.id()
  let dialog:HTMLDialogElement
  const source=player.bookmarkSource!
  const generation=account.sessionGeneration
  const scope=settings.verifiedProfileStamp()
  const work=workOf(player.current!.title,player.current!.artist)
  const at=Math.floor(player.positionMs)
  const book=new TrackBookmarks(source.owner)
  let label=$state('')
  let error=$state(false)
  let rows=$state.raw(book.rows)
  const marks=$derived(rows.filter(row=>momentAction(row,source,work)!=='hidden').sort((a,b)=>a.at-b.at))
  let pending=$state.raw<{mark:Moment; remove:boolean}>()
  const live=$derived.by(()=>{
    const now=player.bookmarkSource
    return !!now && now.owner===source.owner && now.deck===source.deck && now.entry===source.entry &&
      now.ref===source.ref && now.duration===source.duration && account.sessionGeneration===generation &&
      settings.verifiedProfileStamp()===scope
  })
  $effect(()=>{ if(!live) untrack(onclose) })
  onMount(()=>{
    const el=dialog
    const stop=onImportScopeChange(onclose)
    el.showModal()
    return ()=>{stop(); el.close()}
  })

  function add() {
    if (!live || at<0 || at>=source.duration) return
    if (!book.add(source,work,at,label)) {error=true;return}
    rows=book.rows
    label=''
    error=false
  }

  function jump(mark:Moment) {
    if (!live || !marks.includes(mark)) return
    const action=momentAction(mark,source,work)
    if (action==='ask') {pending={mark,remove:false};return}
    if (action!=='seek') return
    player.seek(mark.at)
    onclose()
  }

  function accept() {
    if (!pending || !live || !marks.includes(pending.mark)) return
    const {mark,remove}=pending
    if (!(remove?book.remove(mark):book.bind(mark,source,work))) {error=true;return}
    pending=undefined
    rows=book.rows
    if (!remove) {player.seek(mark.at);onclose()}
  }
</script>

<dialog closedby="any" bind:this={dialog} class="playlist-dialog bookmarks" aria-labelledby={uid}
  oncancel={event=>{event.preventDefault();if (pending) pending=undefined; else onclose()}}
  onkeydown={event=>event.stopPropagation()}>
  <header>
    <h2 id={uid}>{t('Закладки трека')}</h2>
    <IconButton icon="x" label={t('Закрыть')} onclick={onclose}/>
  </header>
  <div class="body">
    {#if pending}
      <b>{pending.remove?t('Удалить закладку?'):t('Другая версия трека')}</b>
      <p>{pending.mark.label} · {formatTime(pending.mark.at)}</p>
      {#if !pending.remove}
        <p>{formatTime(pending.mark.duration)} → {formatTime(source.duration)}</p>
        <p>{t('Перейти к {time} в этой версии и сохранить привязку?',{time:formatTime(pending.mark.at)})}</p>
      {/if}
      <div class="confirm">
        <button class="playlist-btn press" onclick={()=>pending=undefined}>{t('Отмена')}</button>
        <button class="playlist-btn primary press" onclick={accept}>{pending.remove?t('Удалить'):t('Привязать')}</button>
      </div>
    {:else}
      <p>{t('Закладки видны только тебе на этом устройстве.')}</p>
      <form onsubmit={e=>{e.preventDefault();add()}}>
        <b>{formatTime(at)}</b>
        <input class="playlist-name" maxlength="80" aria-label={t('Короткая подпись')} placeholder={t('Короткая подпись')} autocomplete="off" spellcheck="false" bind:value={label}/>
        <button type="submit" class="playlist-btn primary press" disabled={at<0 || at>=source.duration}>{t('Добавить закладку')}</button>
      </form>
      <ol>
        {#each marks as mark (mark.id)}
          {@const action=momentAction(mark,source,work)}
          <li>
            <button class="playlist-btn small press" aria-label={t('Перейти к {time}',{time:formatTime(mark.at)})} disabled={action==='outside'} onclick={()=>jump(mark)}>{formatTime(mark.at)}</button>
            <span>{mark.label}{#if action!=='seek'}<small>{action==='outside'?t('В этой версии нет такого момента'):t('Другая версия трека')}</small>{/if}</span>
            <IconButton icon="trash" label={t('Удалить')} onclick={()=>pending={mark,remove:true}}/>
          </li>
        {:else}
          <li>{t('Закладок пока нет')}</li>
        {/each}
      </ol>
    {/if}
    {#if error}<p role="alert">{t('Не удалось сохранить изменения на этом устройстве')}</p>{/if}
  </div>
</dialog>

<style>
  header,form,li,.confirm {display:flex;align-items:center;gap:var(--sp-3)}
  header {padding:var(--sp-4) var(--sp-5) var(--sp-2);justify-content:space-between}
  h2 {margin:0;font-size:calc(19px * var(--fs,1))}
  .body {padding:var(--sp-2) var(--sp-5) var(--sp-4);min-height:0;overflow-y:auto;overscroll-behavior:contain}
  p, small {display:block;color:var(--text-2);margin-block:0 var(--sp-3)}
  form,.confirm {flex-wrap:wrap}
  .confirm {justify-content:flex-end}
  form .playlist-name {flex:1 1 150px}
  .playlist-btn {min-height:34px;height:auto;white-space:normal}
  ol {padding:0;margin:var(--sp-3) 0 0}
  li {padding-block:var(--sp-2);border-top:1px solid var(--card-line)}
  li span {flex:1;min-width:0;overflow-wrap:anywhere}
  li small {margin:0}
</style>
