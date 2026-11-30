<script lang="ts">
  // Предложение трека от друга (docs/PACK_2.md §13): карточка над плеером справа, по одной, старые первыми.
  // «Играть следом» · «В очередь» · «Не надо» — ответ уходит на сервер, потом трек встаёт в очередь (inbox.svelte.ts).
  import Cover from '../components/Cover.svelte'
  import Icon from '../components/Icon.svelte'
  import { inbox } from '../lib/inbox.svelte'
  import type { InboxAnswer } from '../lib/inbox-core'
  import { pop } from '../lib/motion'
  import { t } from '../lib/i18n.svelte'

  const item = $derived(inbox.waiting[0] ?? null)
  let busy = $state(false)

  async function reply(action: InboxAnswer) {
    if (!item || busy) return
    busy = true
    try {
      await inbox.answer(item, action)
    } finally {
      busy = false
    }
  }
</script>

{#if item?.track}
  {#key item.id}
    <div class="card" role="alertdialog" aria-label={t('Предложение от друга')} in:pop={{ y: 14, scale: 0.96, duration: 260 }} out:pop={{ y: 14, scale: 0.96, duration: 200 }}>
      <div class="head">
        <Cover url={item.track.cover_url} size={48} source={item.track.ref} />
        <span class="meta">
          <small>{t('{name} предлагает', { name: item.from.display_name || '@' + item.from.username })}</small>
          <b>{item.track.title}</b>
          <span class="artist">{item.track.artist}</span>
        </span>
        {#if inbox.waiting.length > 1}
          <span class="more" title={t('Ещё предложения')}>+{inbox.waiting.length - 1}</span>
        {/if}
      </div>
      <div class="actions">
        <button class="pill primary" disabled={busy} onclick={() => reply('next')}><Icon name="play" size={14} />{t('Играть следом')}</button>
        <button class="pill" disabled={busy} onclick={() => reply('queue')}>{t('В очередь')}</button>
        <button class="pill quiet" disabled={busy} onclick={() => reply('no')}>{t('Не надо')}</button>
      </div>
    </div>
  {/key}
{/if}

<style>
  .card {
    position: fixed;
    right: var(--sp-5, 24px);
    bottom: calc(var(--player-h) + var(--sp-4));
    z-index: 59;
    width: min(360px, calc(100vw - 2 * var(--sp-5, 24px)));
    display: grid;
    gap: var(--sp-3);
    padding: var(--sp-3);
    border-radius: var(--radius-l);
    background: var(--surface-3);
    border: 1px solid var(--border-strong);
    box-shadow: 0 10px 30px rgba(0, 0, 0, 0.45);
  }
  .head {
    display: flex;
    align-items: center;
    gap: var(--sp-3);
  }
  .meta {
    flex: 1;
    min-width: 0;
    display: flex;
    flex-direction: column;
  }
  .meta small,
  .artist {
    color: var(--text-3);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
  }
  .meta b,
  .artist {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .more {
    align-self: flex-start;
    padding: 2px var(--sp-2);
    border-radius: 999px;
    background: var(--plate);
    color: var(--text-2);
    font-size: calc(var(--fs-meta) * var(--fs, 1));
    font-weight: 600;
  }
  .actions {
    display: flex;
    gap: var(--sp-2);
  }
  .pill {
    display: inline-flex;
    align-items: center;
    gap: var(--sp-1);
    height: var(--ctl-s);
    padding: 0 var(--sp-3);
    border-radius: 999px;
    font-weight: 600;
    background: var(--plate);
    transition:
      background var(--fast) var(--ease),
      transform var(--fast) var(--ease);
  }
  .pill:hover:not(:disabled) {
    background: var(--hover);
  }
  .pill:active:not(:disabled) {
    transform: scale(0.96);
  }
  .pill:disabled {
    opacity: 0.5;
  }
  .pill.primary {
    background: var(--accent);
    color: var(--accent-ink);
  }
  .pill.quiet {
    margin-left: auto;
    background: none;
    color: var(--text-3);
  }
</style>
