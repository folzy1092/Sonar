<script lang="ts">
  import Tile from '../components/Tile.svelte'
  import TrackRow from '../components/TrackRow.svelte'
  import { t } from '../lib/i18n.svelte'
  import { can, canEditQueue } from '../lib/rooms/room-core'
  import { isRoomContext } from '../lib/rooms/room-context'
  import { roomLive, shareableTrack } from '../lib/rooms/room-live.svelte'
  import { windowsRoomText } from '../lib/rooms/windows-copy'
  import { wave } from '../player/my-wave.svelte'
  import { player } from '../player/player.svelte'
  import type { QueueEntry } from '../player/queue-view'

  let { compact = false } = $props()
  const inRoom = $derived(isRoomContext(player.context))
  const room = $derived(inRoom && roomLive.room && !roomLive.room.closed && roomLive.usable
    && can(roomLive.room, roomLive.me, 'suggest') ? roomLive.room : null)
  const editRoom = $derived(room && canEditQueue(room, roomLive.me))
  // Предпросмотр не подменяет запланированные позиции. Для очереди берём
  // только ближайшее окно, сохраняя ID даже у двух копий одной записи.
  const upcoming = $derived.by(() => {
    const rows: QueueEntry[] = []
    for (let pos = player.pos + 1; pos < Math.min(player.pos + 22, player.order.length); pos++) {
      const i = player.order[pos]
      if (!player.tracks[i]) continue
      rows.push({ id: player.entryIds[i], pos, track: player.tracks[i], manual: player.manualIndices.has(i),
        auto: player.autoIndices.has(i) })
    }
    return rows
  })
  const choices = $derived(wave.active ? upcoming.map(row => row.track)
    : !inRoom ? wave.preview : room ? wave.preview.filter(shareableTrack) : [])
  let height = $state(0)
  const count = $derived(compact ? 3 : height >= 950 ? 7 : 5)

  function pick(i: number) {
    const track = choices[i]
    if (!track) return
    if (inRoom) {
      if (room && shareableTrack(track))
        void roomLive.op({ type: editRoom ? 'queue.add' : 'suggest', ref: track.ref })
      return
    }
    if (wave.active) {
      const row = upcoming[i]
      if (row) void player.playPos(row.pos, row.id)
    } else void wave.start(undefined, false, track.ref)
  }
</script>

<svelte:window bind:innerHeight={height} />
<section class="wave-overview" class:compact>
  <div class="columns">
    <div>
      <h2>{inRoom ? windowsRoomText(editRoom ? 'В очередь комнаты' : 'Предложить в комнату')
        : wave.active ? t('Дальше в Sonar Mix') : t('Предварительный подбор')}</h2>
      {#each choices.slice(0, count) as track, i}
        <TrackRow {track} variant="queue" queueEntry={wave.active ? upcoming[i] : undefined}
          preview={!wave.active} onplay={() => pick(i)} />
      {:else}
        <p role="status">{wave.loading ? t('подбираю…') : wave.error || t('Sonar Mix пока нечего предложить')}</p>
      {/each}
    </div>
    {#if choices.length > count}
      <div>
        <h2>{t('Быстрый выбор')}</h2>
        <div class="covers">
          {#each choices.slice(count, count + (compact ? 3 : height >= 950 ? 12 : 6)) as track, i}
            <Tile title={track.title} subtitle={track.artist} image={track.cover_url} source={track.ref}
              onclick={() => pick(count + i)} />
          {/each}
        </div>
      </div>
    {/if}
  </div>
</section>

<style>
  .wave-overview { container: wave-overview / inline-size; margin-top: var(--sp-4); }
  .compact { margin:var(--sp-2) 0 var(--sp-5); animation:rise-in var(--normal) var(--ease) 100ms backwards }
  .compact .covers { grid-template-columns:repeat(3,minmax(0,1fr)) }
  .compact h2 { font-size:calc(17px * var(--fs,1)) }
  .columns { display: grid; gap: var(--sp-5); }
  .columns > div { min-width: 0; }
  .covers { --card-w: 100%; display: grid; grid-template-columns: repeat(auto-fill, minmax(min(124px, 100%), 1fr)); gap: var(--sp-3); }
  h2 { margin: 0 0 var(--sp-3); font-size: calc(var(--fs, 1) * 20px); }
  p { color: var(--text-2); }
  @container wave-overview (min-width: 840px) {
    .columns:has(.covers) { grid-template-columns: minmax(0, 1.3fr) minmax(0, 1fr); }
  }
</style>
