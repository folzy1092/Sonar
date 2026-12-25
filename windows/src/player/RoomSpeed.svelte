<script lang="ts">
  import Ruler from '../components/Ruler.svelte'
  import { t } from '../lib/i18n.svelte'
  import { can, roomSpeed, type Room, type RoomOp } from '../lib/rooms/room-core'
  import { formatRoomSpeed } from '../lib/rooms/room-speed'
  import { SPEED_MAX, SPEED_MIN } from './tempo.svelte'

  let { room, viewer, onop }: { room: Room; viewer: string; onop: (op: RoomOp) => void } = $props()
  const editable = $derived(!room.closed && can(room, viewer, 'speed.set'))
  let draft = $state<{ id: string; rev: number; viewer: string; value: number } | null>(null)
  const current = $derived(draft?.id === room.id && draft.rev === room.rev && draft.viewer === viewer)
  const value = $derived(current && draft && editable ? draft.value : roomSpeed(room))

  function preview(speed: number | null) {
    if (speed === null) draft = null
    else if (!draft) draft = { id: room.id, rev: room.rev, viewer, value: speed }
    else draft.value = speed
  }

  function change(speed: number) {
    if (!editable || (draft && !current) || speed === roomSpeed(room)) return
    onop({ type: 'speed.set', speed })
  }
</script>

<div class="room-speed">
  <b>{t('В комнате {speed}', { speed: formatRoomSpeed(value) })}</b>
  {#if editable}
    <Ruler label={t('Скорость')} valueText={formatRoomSpeed(value)} {value}
      min={SPEED_MIN} max={SPEED_MAX} step={0.01} px={6} major={10} reset={1}
      onpreview={preview} onchange={change} />
  {:else}
    <small>{room.speed === undefined ? t('Эта комната не поддерживает смену скорости') : t('Скорость меняет хост или диджей')}</small>
  {/if}
</div>

<style>
  .room-speed {
    display: grid;
    grid-template-columns: minmax(0, 1fr);
    gap: 4px;
    margin-top: 8px;
    font-size: calc(14px * var(--fs, 1));
    font-variant-numeric: tabular-nums;
    overflow-wrap: anywhere;
  }
  small { color: var(--text-2); font-size: calc(12px * var(--fs, 1)); }
</style>
