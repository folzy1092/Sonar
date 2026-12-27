<script lang="ts">
  import { tick } from 'svelte'
  import { isPartyContext } from '../player/blend/party-core'
  import { isTauri } from '../lib/tauri'
  import { MAX_QUEUE_FILES, copySelection, reviewFiles } from '../player/queue-files'
  import { isLocalRef } from '../lib/services'
  import { player } from '../player/player.svelte'
  import { remainingClock } from '../player/queue-time'
  import QueueShelf from './QueueShelf.svelte'
  import Icon from './Icon.svelte'
  import { t } from '../lib/i18n.svelte'
  import { tracksText } from '../lib/format'
  import type { QueueSelection } from '../player/queue-selection.svelte'

  let { editor }: { editor: QueueSelection } = $props()
  let shelf = $state(false)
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
      void tick().then(() => selectButton?.focus())
    } else return false
    return true
  }
  $effect(() => { if (!player.queueShelf || editor.enabled) shelf = false })
  const remaining = $derived(player.queueUnbounded ? t('Без ограничения по времени')
    : player.queueWallTime == null ? t('Длительность очереди неизвестна')
    : t('В очереди ≈ {time}', { time: remainingClock(player.queueWallTime, player.positionMs, player.speedTarget) }))
  const n = $derived(editor.selected.size)
  const pinned = $derived(n > 0 && [...editor.selected].every(id => player.pinRanks.has(id)))
  const copying = $derived(isTauri && player.current && !player.sharedSessionProtected
    ? copySelection(editor.enabled ? editor.selected : new Set([player.entryIds[player.order[player.pos]]])) : null)
  const tooMany = $derived(copying && copying.refs.length > MAX_QUEUE_FILES)
  $effect(() => { if (!editor.entries.length && editor.enabled) editor.close() })
</script>

{#if player.current || player.queueShelf}
  <div class="queue-tools" class:active={editor.enabled}>
    {#if player.current && !editor.enabled}<span class="remaining">{remaining}</span>{/if}
    {#if !editor.enabled && player.setOwner && (player.setMap.played.length || player.setMap.saved.length)}
      <button class="press" onclick={() => player.setMap.open = true}><Icon name="waveform" size={15} />{t('Переходы сета')}</button>
    {/if}
    {#if !editor.enabled && player.queueShelf}
      <button class="press" bind:this={shelfButton} aria-expanded={shelf} onclick={() => shelf = !shelf}><Icon name="bookmark" size={15} />{t('Мои очереди')}</button>
    {/if}
    {#if player.current && isTauri && !player.sharedSessionProtected && (editor.enabled ? n && !editor.confirm : isLocalRef(player.current.ref))}
      <button class="press copy" disabled={!copying || !!tooMany} onclick={() => copying && reviewFiles(copying)}>
        <Icon name="copy" size={15} />{tooMany ? t('Выбери не больше {n} файлов', { n: MAX_QUEUE_FILES }) : copying ? t('Скопировать файлы') : t('Только локальные файлы')}
      </button>
    {/if}
    {#if editor.enabled}
      <button class="press" aria-label={t('Выйти из выбора')} title={t('Выйти из выбора')} onclick={editor.close}><Icon name="x" size={16} /></button>
      <span aria-live="polite">{t('Выбрано: {tracks}', {tracks: tracksText(n)})}</span>
      <button class="press" onclick={editor.all}>{n === editor.entries.length ? t('Снять выбор') : t('Выбрать все')}</button>
      {#if !editor.confirm}
        {#if !isPartyContext(player.context)}
          {@const label = pinned ? t('Снять закрепление треков') : t('Закрепить перед перемешиванием')}
          <button class="press" aria-label={label} title={label} disabled={!n}
            onclick={() => { if (player.pinUpcoming(editor.selected, !pinned)) editor.close() }}>
            <Icon name="pin" size={17} />{#if n}{label}{/if}
          </button>
        {/if}
        <button class="press" aria-label={t('Следующими')} title={t('Следующими')} disabled={!n} onclick={() => editor.apply('first')}><Icon name="playNext" size={17} /></button>
        <button class="press" aria-label={t('В конец очереди')} title={t('В конец очереди')} disabled={!n} onclick={() => editor.apply('last')}><Icon name="queue" size={17} /></button>
        <button class="press" aria-label={t('Убрать из очереди')} title={t('Убрать из очереди')} disabled={!n} onclick={() => n === editor.entries.length ? editor.clear() : editor.apply('remove')}><Icon name="trash" size={16} /></button>
      {/if}
      <button class="press" class:danger={editor.confirm} onclick={editor.clear}>{editor.confirm ? t('Очистить очередь?') : t('Очистить очередь')}</button>
    {:else if editor.entries.length}
      <button class="press" bind:this={selectButton} onclick={() => editor.enabled = true}><Icon name="check" size={15} />{t('Выбрать треки')}</button>
    {/if}
    {#if shelf && player.queueShelf}
      {#key player.queueShelf}
        <QueueShelf owner={player.queueShelf} close={() => shelf = false} />
      {/key}
    {/if}
  </div>
{/if}

<style>
  .remaining { font-variant-numeric: tabular-nums; margin-inline-end: auto; }
  .queue-tools {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: var(--sp-1);
    font-size: var(--fs-meta);
    color: var(--text-2);
  }
  .active {
    padding-block: var(--sp-1);
    position: sticky;
    top: 0;
    z-index: 2;
    background: var(--surface-0-solid);
  }
  button {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    gap: var(--sp-1);
    min-height: var(--ctl-s);
    min-width: var(--ctl-s);
    padding-inline: var(--sp-2);
    border-radius: 999px;
    color: var(--text-2);
    font-size: inherit;
    font-weight: 600;
  }
  button:hover:not(:disabled), button:focus-visible { color: var(--text); background: var(--hover); }
  button:disabled { opacity: .45; }
  .copy:disabled { opacity: 1; }
  .danger { color: var(--danger); }
</style>
