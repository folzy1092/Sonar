<script lang="ts">
  import './room-actions.css'
  import Icon from '../../components/Icon.svelte'
  import { t } from '../../lib/i18n.svelte'
  import { roomLive } from '../../lib/rooms/room-live.svelte'
  import { router } from '../../app/router.svelte'

  let entering = $state<string | null>(null)

  function enter(id: string) {
    if (roomLive.joining || roomLive.busy) return
    entering = id
    void roomLive.accept(id)
  }

  // Только после снимка сервера. Уход со страницы отменяет переход, но не само участие.
  $effect(() => {
    if (!entering || roomLive.joining) return
    if (roomLive.room?.id === entering && router.page === 'community') router.go('social', 'room')
    entering = null
  })
</script>

{#each roomLive.invites as invite (invite.room_id)}
  <div class="bar">
    <span class="badge"><Icon name="group" size={18} /></span>
    <span class="text">
      <b>{t('{name} зовёт тебя в комнату', { name: invite.from })}</b>
      <small>{t('Войдёшь — у вас будет общая очередь, играет у всех одновременно.')}</small>
    </span>
    <span class="actions">
      <button class="room-ghost press" onclick={() => roomLive.decline(invite.room_id)}>{t('Не сейчас')}</button>
      <button class="room-primary press" disabled={roomLive.joining || roomLive.busy} onclick={() => enter(invite.room_id)}>{t('Войти')}</button>
    </span>
  </div>
{/each}

<style>
  .bar {
    display: flex;
    align-items: center;
    gap: 14px;
    flex-wrap: wrap;
    padding: 12px 14px;
    border-radius: var(--radius-l);
    border: 1px solid var(--card-line);
    background: var(--plate);
  }
  .badge {
    display: grid;
    place-items: center;
    width: 36px;
    height: 36px;
    flex-shrink: 0;
    border-radius: 50%;
    background: color-mix(in srgb, var(--accent) 18%, transparent);
    color: var(--accent);
  }
  .text {
    display: flex;
    flex-direction: column;
    gap: 1px;
    min-width: 0;
    flex: 1 1 220px;
    overflow-wrap: anywhere;
  }
  .text b {
    font-size: calc(14px * var(--fs, 1));
    font-weight: 600;
  }
  .text small {
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-3);
  }
  .actions {
    display: flex;
    flex-wrap: wrap;
    justify-content: flex-end;
    margin-inline-start: auto;
    gap: 8px;
  }
</style>
