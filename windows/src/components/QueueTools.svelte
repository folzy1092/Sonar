<script lang="ts">
  import { player } from '../player/player.svelte'
  import { remainingClock } from '../player/queue-time'
  import Icon from './Icon.svelte'
  import { t } from '../lib/i18n.svelte'
  import { tracksText } from '../lib/format'
  import type { QueueSelection } from '../player/queue-selection.svelte'

  let { editor }: { editor: QueueSelection } = $props()
  const remaining = $derived(player.queueUnbounded ? t('Без ограничения по времени')
    : player.queueWallTime == null ? t('Длительность очереди неизвестна')
    : t('В очереди ≈ {time}', { time: remainingClock(player.queueWallTime, player.positionMs, player.speedTarget) }))
  const n = $derived(editor.selected.size)
  $effect(() => { if (!editor.entries.length && editor.enabled) editor.close() })
</script>

{#if player.current}
  <div class="queue-tools" class:active={editor.enabled}>
    {#if !editor.enabled}<span class="remaining">{remaining}</span>{/if}
    {#if editor.enabled}
      <button class="press" aria-label={t('Выйти из выбора')} title={t('Выйти из выбора')} onclick={editor.close}><Icon name="x" size={16} /></button>
      <span aria-live="polite">{t('Выбрано: {tracks}', {tracks: tracksText(n)})}</span>
      <button class="press" onclick={editor.all}>{n === editor.entries.length ? t('Снять выбор') : t('Выбрать все')}</button>
      {#if !editor.confirm}
        <button class="press" aria-label={t('Следующими')} title={t('Следующими')} disabled={!n} onclick={() => editor.apply('first')}><Icon name="playNext" size={17} /></button>
        <button class="press" aria-label={t('В конец очереди')} title={t('В конец очереди')} disabled={!n} onclick={() => editor.apply('last')}><Icon name="queue" size={17} /></button>
        <button class="press" aria-label={t('Убрать из очереди')} title={t('Убрать из очереди')} disabled={!n} onclick={() => n === editor.entries.length ? editor.clear() : editor.apply('remove')}><Icon name="trash" size={16} /></button>
      {/if}
      <button class="press" class:danger={editor.confirm} onclick={editor.clear}>{editor.confirm ? t('Очистить очередь?') : t('Очистить очередь')}</button>
    {:else if editor.entries.length}
      <button class="press" onclick={() => editor.enabled = true}><Icon name="check" size={15} />{t('Выбрать треки')}</button>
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
  .danger { color: var(--danger); }
</style>
