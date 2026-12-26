<script lang="ts">
  import type { Snippet } from 'svelte'
  import IconButton from '../../components/IconButton.svelte'
  import { tracksText } from '../format'
  import { t } from '../i18n.svelte'
  import { saveToMine } from '../save-mine.svelte'
  import { roomSelection } from './room-selection.svelte'

  let { action }: { action: Snippet<[() => void, boolean, string]> } = $props()
  const selection = $derived(roomSelection.current)
  const pageSize = 5
  let index = $state(0)
  const pages = $derived(Math.ceil((selection?.tracks.length ?? 0) / pageSize))
  const page = $derived(Math.min(index, Math.max(0, pages - 1)))
</script>

{#if selection}
  {#key selection}
    {@const shown = selection}
    {@const title = t('Треки из комнаты')}
    <section aria-label={title} class="room-selection">
      <div class="line">
        <b>{title} · {tracksText(shown.tracks.length)}</b>
        <IconButton icon="x" label={t('Закрыть')} disabled={roomSelection.saving} onclick={() => roomSelection.dismiss(shown)} />
      </div>
      <small>{t('Доступные тебе треки из общей очереди. Подборку можно сохранить в новый плейлист.')}</small>
      {#if shown.changed}
        <small role="status">{t('Состав изменился. Проверь список перед сохранением.')}</small>
      {/if}
      <ol start={page * pageSize + 1} aria-live="polite">
        {#each shown.tracks.slice(page * pageSize, (page + 1) * pageSize) as track (track.ref)}
          <li>{[track.artist, track.title].filter(Boolean).join(' — ')}</li>
        {/each}
      </ol>
      <div class="line">
        {#if pages > 1}
          <div class="steps">
            <IconButton icon="chevronLeft" label={t('Назад')} disabled={!page} onclick={() => index = page - 1} />
            <span>{page + 1} / {pages}</span>
            <IconButton icon="chevronRight" label={t('Далее')} disabled={page + 1 >= pages} onclick={() => index = page + 1} />
          </div>
        {/if}
        {@render action(() => void roomSelection.save(shown, title, saveToMine), roomSelection.saving,
          roomSelection.saving ? t('Проверяю…') : t('Сохранить подборку'))}
      </div>
    </section>
  {/key}
{/if}

<style>
  .room-selection {
    min-width: 0;
    display: grid;
    grid-template-columns: minmax(0, 1fr);
    gap: 8px;
    padding: 16px;
    border-radius: var(--radius-l);
    border: 1px solid var(--card-line);
    background: var(--plate);
    color: var(--text);
    font-size: calc(14px * var(--fs, 1));
    overflow-wrap: anywhere;
  }
  .line, .steps { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
  .line { justify-content: space-between; }
  .steps { font-variant-numeric: tabular-nums; }
  b { font-weight: 600; }
  small, li { color: var(--text-2); line-height: 1.45; }
  ol { margin: 0; padding-inline-start: 3em; }
</style>
