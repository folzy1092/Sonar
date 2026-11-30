<script lang="ts">
  // Реакция на трек, который у друга играет сейчас (PACK_2 §12): шесть эмодзи, не чаще раза в 30 с одному другу.
  import { inbox } from '../lib/inbox.svelte'
  import { REACTIONS } from '../lib/inbox-core'
  import { t } from '../lib/i18n.svelte'
  import type { Track } from '../lib/api'

  let { username, track }: { username: string; track: Pick<Track, 'ref' | 'title' | 'artist' | 'cover_url' | 'duration_ms'> } = $props()
  let picked = $state('')
  const can = $derived(inbox.usable && inbox.canReactTo(username))

  async function send(emoji: string) {
    picked = emoji
    await inbox.react(username, track, emoji)
  }
</script>

<div class="react" role="group" aria-label={t('Реакция')}>
  {#each REACTIONS as e (e)}
    <button class="press" class:picked={picked === e && !can} disabled={!can} title={can ? t('Отправить реакцию') : t('Можно раз в 30 секунд')} onclick={() => send(e)}>{e}</button>
  {/each}
</div>

<style>
  .react {
    display: flex;
    gap: var(--sp-1);
  }
  button {
    width: var(--ctl-s);
    height: var(--ctl-s);
    border-radius: 50%;
    font-size: 17px;
    line-height: 1;
    background: transparent;
    transition:
      background var(--fast) var(--ease),
      transform var(--fast) var(--ease),
      opacity var(--fast) var(--ease);
  }
  button:hover:not(:disabled) {
    background: var(--hover);
    transform: scale(1.12);
  }
  button:disabled {
    opacity: 0.35;
    cursor: default;
  }
  button.picked {
    opacity: 1;
    background: var(--plate);
  }
</style>
