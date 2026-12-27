<script lang="ts">
  import { onMount, tick } from 'svelte'
  import Icon from '../components/Icon.svelte'
  import IconButton from '../components/IconButton.svelte'
  import { router } from '../app/router.svelte'
  import { api } from '../lib/api'
  import { t } from '../lib/i18n.svelte'
  import { onImportScopeChange } from '../lib/import-scope'
  import { importStamp } from '../lib/save-mine.svelte'
  import { folderName, folderTree, restoreFolders, undoFor, type FolderItem, type FolderRows, type FolderUndo } from '../lib/collection-folders'
  import './playlist-actions.css'

  let { lists, onclose }: { lists: { id:string; name:string; smart:boolean }[]; onclose: () => void } = $props()
  const uid = $props.id(), scope = importStamp()
  let dialog: HTMLDialogElement
  let input = $state<HTMLInputElement>()
  let rows = $state.raw<FolderRows>({})
  let ready = $state(false), busy = $state(false), error = $state(''), current = $state('')
  let action = $state<'new' | 'rename' | 'delete' | 'move' | ''>('')
  let item = $state<FolderItem>(), undo = $state<FolderUndo>(), name = $state('')
  let active = true
  const tree = $derived(folderTree(rows))
  const here = $derived(tree.resolve(current))
  const children = $derived([...tree.names].filter(([id]) => tree.parent(id) === here)
    .map(([id,name]): FolderItem => ({id,name,kind:'folder'})).sort((a,b) => a.name.localeCompare(b.name)))
  const visible = $derived(lists.filter(p => tree.playlist(p.id) === here))
  const conflict = () => t('Папки изменились на другом устройстве. Повтори действие.')
  const allowed = $derived(item && tree.canMove(item,here))
  const title = $derived(tree.names.get(here) || t('Все плейлисты'))
  let origin = ''

  function back() {
    if (busy) return
    if (!action) { onclose(); return }
    current = origin
    item = undefined
    action = ''
    error = ''
  }

  async function begin(mode: typeof action, selection?: FolderItem) {
    origin = here
    item = selection
    name = selection?.name ?? ''
    action = mode
    error = ''
    await tick()
    if (mode === 'rename' || mode === 'new') { input?.focus(); input?.select() }
  }

  async function run(edits?: FolderRows, reversing = false) {
    if (busy) return
    busy = true
    error = ''
    try {
      const [ok, next] = await api.collectionFolders(scope, edits ? rows : undefined, edits)
      if (!active || scope !== importStamp()) return
      const previous = rows
      rows = next
      ready = true
      if (edits) {
        undo = ok && !reversing ? undoFor(previous, edits) : undefined
        if (!ok) error = conflict()
        current = tree.resolve(ok ? here : origin)
        action = ''
        item = undefined
      }
    } catch {
      if (active) error = edits ? t('Не удалось сохранить изменения папок') : t('Не удалось открыть папки')
    } finally {
      busy = false
    }
  }
  function reverse() {
    if (!undo) return
    const changes = restoreFolders(rows,undo)
    if (changes) void run(changes,true)
    else { undo = undefined; error = conflict() }
  }
  function saveName() {
    const value = folderName(name)
    if (!value) return
    if (action === 'new') {
      const id = crypto.randomUUID()
      void run({['name.'+id]:value, ['parent.'+id]:here})
    } else if (item) void run({['name.'+item.id]:value})
  }
  function move() {
    if (item && allowed) void run({[(item.kind === 'folder' ? 'parent.' : 'playlist.') + item.id]:here})
  }

  onMount(() => {
    const stop = onImportScopeChange(() => { active = false; onclose() })
    dialog.showModal()
    void run()
    return () => { active = false; stop(); dialog.close() }
  })
</script>

<dialog closedby="any" bind:this={dialog} class="playlist-dialog" aria-labelledby={uid}
  oncancel={e => { e.preventDefault(); back() }} onkeydown={e => e.stopPropagation()}>
  <header>
    <h2 id={uid}>{action === 'move' ? t('Переместить в папку') : action === 'delete' ? t('Удалить папку?') : t('Папки')}</h2>
    <IconButton icon="x" label={t('Закрыть')} disabled={busy} onclick={onclose}/>
  </header>
  <div class="body">
    {#if error}<p role="alert">{error}</p>{/if}
    {#if busy}<p role="status">{t('Загрузка…')}</p>{/if}
    {#if !ready}
      {#if !busy}<button class="playlist-btn" onclick={() => run()}>{t('Повторить')}</button>{/if}
    {:else if action === 'delete' && item}
      <strong>{item.name}</strong>
      <p>{t('Содержимое вернётся в «Все плейлисты».')}</p>
    {:else if action === 'rename' || action === 'new'}
      <form onsubmit={e => {e.preventDefault(); saveName()}}>
        <input class="playlist-name" bind:this={input} bind:value={name} aria-label={t('Название папки')} placeholder={t('Название папки')} maxlength="120" disabled={busy}/>
        <button class="playlist-btn primary" disabled={busy || !folderName(name) || folderName(name) === item?.name}>
          {action === 'new' ? t('Создать') : t('Переименовать')}
        </button>
      </form>
    {:else}
      {#if item}<p>{item.name}</p>{/if}
      <div class="path">
        {#if here}<IconButton icon="chevronLeft" label={t('Назад')} disabled={busy} onclick={() => current = tree.parent(here)}/>{/if}
        <strong>{title}</strong>
      </div>
      {#each children as child (child.id)}
        <div class="line">
          <button class="entry press" disabled={busy || item?.kind === 'folder' && item.id === child.id} onclick={() => current = child.id}>
            <Icon name="library" size={18}/><span>{child.name}</span>
          </button>
          {#if !action}
            <button class="playlist-btn ghost" disabled={busy} onclick={() => begin('move',child)}>{t('Переместить в папку')}</button>
            <IconButton icon="pencil" label={t('Переименовать')} disabled={busy} onclick={() => begin('rename',child)}/>
            <IconButton icon="trash" label={t('Удалить')} disabled={busy} onclick={() => begin('delete',child)}/>
          {/if}
        </div>
      {/each}
      {#if !action}
        {#each visible as p (p.id)}
          <div class="line">
            <button class="entry press" disabled={busy} onclick={() => { onclose(); router.go('playlist',p.id) }}>
              <Icon name={p.smart ? 'adjustments' : 'playlist'} size={18}/><span>{p.name}</span>
            </button>
            <button class="playlist-btn ghost" disabled={busy} onclick={() => begin('move',{kind:'playlist', id:p.id, name:p.name})}>{t('Переместить в папку')}</button>
          </div>
        {/each}
      {/if}
    {/if}
  </div>
  {#if ready}
    <footer>
      {#if action}
        <button class="playlist-btn ghost" disabled={busy} onclick={back}>{t('Отмена')}</button>
        {#if action === 'move'}
          <button class="playlist-btn primary" disabled={busy || !allowed} onclick={move}>{t('Переместить сюда')}</button>
        {:else if action === 'delete' && item}
          {@const id = item.id}
          <button class="playlist-btn primary" disabled={busy} onclick={() => run({['name.'+id]:''})}>{t('Удалить')}</button>
        {/if}
      {:else}
        {#if undo}<button class="playlist-btn ghost" disabled={busy} onclick={reverse}>{t('Отменить')}</button>{/if}
        <button class="playlist-btn primary" disabled={busy} onclick={() => begin('new')}><Icon name="plus" size={16}/>{t('Новая папка')}</button>
      {/if}
    </footer>
  {/if}
</dialog>

<style>
  header, footer, form, .line, .entry, .path { display:flex; align-items:center; gap:8px }
  header, footer { padding:14px 20px; justify-content:space-between }
  h2 { font-size:calc(18px * var(--fs,1)) }
  .body { min-height:0; overflow-y:auto; overscroll-behavior:contain; padding:0 20px 12px }
  .line, form, footer { flex-wrap:wrap }
  .line, footer { border-top:1px solid var(--card-line) }
  .line, .path { padding-block:6px; min-height:42px }
  .entry { flex:1 1 42%; text-align:start; min-height:38px; min-width:0 }
  .entry span { overflow-wrap:anywhere }
  .entry:hover:not(:disabled) { color:var(--accent) }
  .entry:disabled { opacity:.5 }
  .playlist-btn { white-space:normal; min-height:36px; height:auto; max-width:100% }
  p { color:var(--text-2); margin-block:10px }
  @media (max-height:420px) {
    dialog.playlist-dialog[open] { overflow:auto }
    .body { overflow:visible }
  }
</style>
