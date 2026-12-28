<script lang="ts">
  import { tick } from 'svelte'
  import { account } from '../lib/account.svelte'
  import { saveQueue } from '../lib/save-mine.svelte'
  import { hasLayer } from '../lib/focus-layer'
  import { isPartyContext } from '../player/blend/party-core'
  import { isTauri } from '../lib/tauri'
  import { MAX_QUEUE_FILES, copySelection, fileGrip, reviewFiles } from '../player/queue-files'
  import { isLocalRef } from '../lib/services'
  import { player } from '../player/player.svelte'
  import { remainingClock } from '../player/queue-time'
  import QueueShelf from './QueueShelf.svelte'
  import Icon from './Icon.svelte'
  import { t } from '../lib/i18n.svelte'
  import { tracksText } from '../lib/format'
  import type { QueueSelection } from '../player/queue-selection.svelte'

  let { editor, withSaveQueue = false }: { editor: QueueSelection; withSaveQueue?: boolean } = $props()
  let shelf = $state(false)
  let saving = $state(false)
  let session = account.sessionGeneration
  $effect.pre(() => {
    const next = account.sessionGeneration
    if (session !== next) { session = next; editor.close() }
  })
  let host = $state<HTMLDivElement>()
  let closeButton = $state<HTMLButtonElement>()
  async function open() {
    editor.enabled = true
    await tick()
    closeButton?.focus({ preventScroll: true })
  }
  async function save(selected?: ReadonlySet<number>) {
    if (saving || selected?.size === 0) return
    saving = true
    const started = session
    try {
      if (await saveQueue(selected) && selected && session === started && editor.enabled
        && selected.size === editor.selected.size && [...selected].every(id => editor.selected.has(id))) {
        editor.close()
        await tick()
        selectButton?.focus({ preventScroll: true })
      }
    } finally { saving = false }
  }
  $effect(() => {
    const area = host?.closest<HTMLElement>('[data-queue-scroll]')
    if (!area) return
    function key(e: KeyboardEvent) {
      if (!editor.enabled || e.defaultPrevented || hasLayer() || (e.target as Element)?.closest('input, textarea, [contenteditable=true]')) return
      if (e.key === 'Escape') back()
      else if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'a') editor.selectAll()
      else return
      e.stopPropagation()
      e.preventDefault()
    }
    area.addEventListener('keydown', key)
    return () => area.removeEventListener('keydown', key)
  })
  let shelfButton = $state<HTMLButtonElement>()
  let selectButton = $state<HTMLButtonElement>()
  export function back() {
    if (shelf) {
      shelf = false
      shelfButton?.focus()
    } else if (editor.confirm) {
      editor.confirm = false
    } else if (editor.enabled) {
      editor.close()
      void tick().then(() => selectButton?.focus({ preventScroll: true }))
    } else return false
    return true
  }
  $effect(() => { if (!player.queueShelf || editor.enabled) shelf = false })
  const remaining = $derived(player.queueUnbounded ? t('Без ограничения по времени')
    : player.queueWallTime == null ? t('Длительность очереди неизвестна')
    : t('В очереди ≈ {time}', { time: remainingClock(player.queueWallTime, player.positionMs, player.speedTarget) }))
  const reason = $derived(t('Переставлять, закреплять и удалять можно только следующие треки вне перехода.'))
  const n = $derived(editor.selected.size)
  const pinned = $derived(n > 0 && [...editor.selected].every(id => player.pinRanks.has(id)))
  const copying = $derived(isTauri && player.current && !player.sharedSessionProtected
    ? copySelection(editor.enabled ? editor.selected : new Set([player.entryIds[player.order[player.pos]]])) : null)
  const copyHint = $derived(typeof navigator !== 'undefined' && /Windows/.test(navigator.userAgent)
    ? t('Перетащи в Проводник или нажми для выбора папки') : t('Скопировать файлы'))
  const tooMany = $derived(copying && copying.refs.length > MAX_QUEUE_FILES)
  $effect(() => { if (!editor.entries.length && editor.enabled) editor.close() })
</script>

{#if player.current || player.queueShelf}
  <div class="queue-tools" data-queue-selection-keys class:active={editor.enabled} bind:this={host}>
    <div class="modes">
      <div class="mode idle" class:shown={!editor.enabled} inert={editor.enabled}>
        {#if player.current}<span class="remaining">{remaining}</span>{/if}
        {#if player.setOwner && (player.setMap.played.length || player.setMap.saved.length)}
          <button class="press" onclick={() => player.setMap.open = true}><Icon name="waveform" size={15} />{t('Переходы сета')}</button>
        {/if}
        {#if player.queueShelf}
          <button class="press" bind:this={shelfButton} aria-expanded={shelf} onclick={() => shelf = !shelf}><Icon name="bookmark" size={15} />{t('Мои очереди')}</button>
        {/if}
        {#if isTauri && player.current && !player.sharedSessionProtected && isLocalRef(player.current.ref)}
          <button class="press" use:fileGrip={() => copying} title={copyHint} onclick={() => { const copy = copySelection(new Set([player.entryIds[player.order[player.pos]]])); if (copy) void reviewFiles(copy) }}>
            <Icon name="copy" size={15} />{t('Скопировать файлы')}
          </button>
        {/if}
        {#if withSaveQueue && player.tracks.length}
          <button class="press" disabled={saving} onclick={() => save()}><Icon name="addCircle" size={15} />{t('Сохранить как плейлист')}</button>
        {/if}
        {#if editor.entries.length}
          <button class="press choose" bind:this={selectButton} onclick={open}><Icon name="check" size={15} />{t('Выбрать треки')}</button>
        {/if}
      </div>
      {#if editor.entries.length}
        <div class="mode editing" class:shown={editor.enabled} inert={!editor.enabled}>
          <div class="summary">
            <button class="press round" bind:this={closeButton} aria-label={t('Выйти из выбора')} title={t('Выйти из выбора')} onclick={() => { editor.confirm = false; back() }}><Icon name="x" size={16} /></button>
            <span class="count" aria-live={editor.enabled ? 'polite' : 'off'}>{t('Выбрано: {tracks}', {tracks: tracksText(n)})}</span>
            <button class="press all" title={t('Ранее, сейчас и далее, включая треки ниже по списку')} onclick={editor.all}>{n === editor.entries.length ? t('Снять выбор') : t('Выбрать все')}</button>
          </div>
          <div class="actions">
            <button class="press round" aria-label={t('Сохранить выбранные как плейлист')} title={t('Сохранить выбранные как плейлист')} disabled={!n || saving || editor.confirm} onclick={() => save(new Set(editor.selected))}><Icon name="playlistAdd" size={17} /><span class="save-label">{t('Новый плейлист')}</span></button>
            {#if isTauri && !player.sharedSessionProtected}
              <button class="press round" use:fileGrip={() => copying} aria-label={tooMany ? t('Выбери не больше {n} файлов', { n: MAX_QUEUE_FILES }) : copying ? t('Скопировать файлы') : t('Только локальные файлы')} title={tooMany ? t('Выбери не больше {n} файлов', { n: MAX_QUEUE_FILES }) : copying ? copyHint : t('Только локальные файлы')} disabled={!n || !copying || !!tooMany || editor.confirm} onclick={() => copying && reviewFiles(copying)}><Icon name="copy" size={16} /></button>
            {/if}
            <span class="divider" aria-hidden="true"></span>
            <div class="tail" role="group" aria-label={reason} title={!editor.canEdit ? reason : undefined}>
              {#if !isPartyContext(player.context)}
                {@const label = pinned ? t('Снять закрепление треков') : t('Закрепить перед перемешиванием')}
                <button class="press round" aria-label={label} title={editor.canEdit ? label : reason} disabled={!editor.canEdit || editor.confirm}
                  onclick={() => { if (editor.canEdit && player.pinUpcoming(editor.selected, !pinned)) editor.close() }}>
                  <Icon name="pin" size={17} />
                </button>
              {/if}
              <button class="press round" aria-label={t('Следующими')} title={editor.canEdit ? t('Следующими') : reason} disabled={!editor.canEdit || editor.confirm} onclick={() => editor.apply('first')}><Icon name="playNext" size={17} /></button>
              <button class="press round" aria-label={t('В конец очереди')} title={editor.canEdit ? t('В конец очереди') : reason} disabled={!editor.canEdit || editor.confirm} onclick={() => editor.apply('last')}><Icon name="queue" size={17} /></button>
              <button class="press round" aria-label={t('Убрать из очереди')} title={editor.canEdit ? t('Убрать из очереди') : reason} disabled={!editor.canEdit || editor.confirm} onclick={() => n === editor.mutable.size ? editor.clear() : editor.apply('remove')}><Icon name="trash" size={16} /></button>
            </div>
            <button class="press clear" title={t('Убрать все следующие треки. Текущий трек и история останутся.')} class:danger={editor.confirm} disabled={!editor.mutable.size} onclick={editor.clear}>{editor.confirm ? t('Очистить очередь?') : t('Очистить очередь')}</button>
          </div>
        </div>
      {/if}
    </div>
    {#if shelf && player.queueShelf}
      {#key player.queueShelf}
        <QueueShelf owner={player.queueShelf} close={() => shelf = false} />
      {/key}
    {/if}
  </div>
{/if}

<style>
  .queue-tools { container-type: inline-size; min-width: 0; font-size: var(--fs-meta); color: var(--text-2); }
  .queue-tools.active { position: sticky; top: 0; z-index: 2; }
  .modes { display: grid; align-items: center; }
  /* Оба режима занимают одну ячейку: анимация не удваивает панель и не сдвигает очередь. */
  .mode {
    grid-area: 1 / 1; min-width: 0; display: flex; flex-wrap: wrap; align-items: center; gap: var(--sp-1);
    visibility: hidden; opacity: 0; transform: translateY(3px); pointer-events: none;
    transition: opacity var(--fast) var(--ease), transform var(--fast) var(--ease), visibility 0s var(--fast);
  }
  .mode.shown { visibility: visible; opacity: 1; transform: none; pointer-events: auto; transition-delay: 0s; }
  .editing { width: fit-content; max-width: 100%; padding: var(--sp-1); border-radius: var(--radius-l);
    border: 1px solid var(--card-line); background: var(--surface-1); box-shadow: var(--sheen); }
  .summary, .actions, .tail { display: flex; align-items: center; flex-wrap: wrap; min-width: 0; gap: 2px; }
  .remaining { margin-inline-end: auto; }
  .count, .remaining { font-variant-numeric: tabular-nums; }
  .count { color: var(--text); font-weight: 600; padding-inline: var(--sp-1); }
  .divider { height: var(--ic-s); width: 1px; background: var(--card-line); }
  button { display: inline-flex; align-items: center; justify-content: center; gap: var(--sp-1);
    min-height: var(--ctl-s); min-width: var(--ctl-s); padding-inline: var(--sp-2); border-radius: 999px;
    color: var(--text-2); font: inherit; font-weight: 600; transition: background var(--fast) var(--ease), color var(--fast) var(--ease); }
  .round { padding: 0; }
  .save-label { padding-inline-end: var(--sp-2); }
  @container (max-width: 470px) { .save-label { display:none; } }
  .all, .choose { background: var(--plate); border: 1px solid var(--card-line); }
  button:hover:not(:disabled), button:focus-visible { color: var(--text); background: var(--hover); }
  button:focus-visible { outline: 2px solid var(--text); outline-offset: -2px; }
  button:disabled { opacity: .42; }
  .danger { color: var(--danger); background: var(--plate); }
  :global(.no-motion) .mode { transform: none; }
  @media (prefers-reduced-motion: reduce) { .mode { transform: none; } }
</style>
