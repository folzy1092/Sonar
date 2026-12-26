<script lang="ts">
  // Общий предпросмотр для «Сообщества» и личного диалога. После сетевого сбоя повторяем тот же снимок.
  import { onMount, untrack, type Snippet } from 'svelte'
  import IconButton from '../../components/IconButton.svelte'
  import Cover from '../../components/Cover.svelte'
  import Choice from '../../components/settings/Choice.svelte'
  import { player } from '../../player/player.svelte'
  import { account } from '../../lib/account.svelte'
  import { tracksText } from '../../lib/format'
  import { t } from '../../lib/i18n.svelte'
  import { prepareSeed, sameSelection, type RoomSeed, type SeedMode } from '../../lib/rooms/room-seed'
  import { ROOM_QUEUE_MAX } from '../../lib/rooms/room-core'

  let { busy, send, cancel, actions }: {
    busy: boolean
    send: (seed: RoomSeed) => Promise<void>
    cancel: () => void
    actions: Snippet<[() => void, boolean]>
  } = $props()

  const owner = untrack(() => account.sessionGeneration)
  let all = $state.raw(untrack(() => prepareSeed(player)))
  let mode = $state<SeedMode>(untrack(() => all.tracks.length ? 'all' : 'empty'))
  let selected = $state.raw(untrack(() => mode === 'all' ? all : prepareSeed(player, 'empty')))
  let attempt: RoomSeed | null = null
  let changed = $state(false)
  let sent = $state(false)
  const pageSize = 5
  let page = $state(untrack(() => Math.floor(selected.pos / pageSize)))
  let panel: HTMLDivElement
  let mounted = true
  const first = $derived(selected.tracks[selected.pos])
  const options = $derived.by(() => {
    const choices: { id: SeedMode; label: string; disabled: boolean }[] = []
    if (all.tracks.length) choices.push({ id: 'all', label: t('Моя очередь') + ' · ' + tracksText(all.tracks.length), disabled: busy })
    if (all.currentAvailable && all.tracks.length > 1) choices.push({ id: 'current', label: t('Только этот трек'), disabled: busy })
    choices.push({ id: 'empty', label: t('Пустая комната'), disabled: busy })
    return choices
  })

  $effect(() => {
    if (account.sessionGeneration !== owner) cancel()
  })
  onMount(() => {
    panel.querySelector<HTMLButtonElement>('button:not(:disabled)')?.focus({ preventScroll: true })
    return () => { mounted = false }
  })

  function select(value: SeedMode) {
    const fresh = prepareSeed(player)
    changed = !sameSelection(all, fresh)
    if (changed) all = fresh
    mode = !all.tracks.length ? 'empty' : value === 'current' && (!all.currentAvailable || all.tracks.length === 1) ? 'all' : value
    selected = prepareSeed(player, mode)
    attempt = null
    page = Math.floor(selected.pos / pageSize)
  }

  async function submit() {
    if (busy || sent || owner !== account.sessionGeneration || selected.tooLong) return
    const fresh = prepareSeed(player, mode, selected.requestId)
    if (!sameSelection(selected, fresh)) {
      select(mode)
      changed = true
      return
    }
    sent = true
    attempt ??= {
      ...fresh,
      stillCurrent: () => mounted && owner === account.sessionGeneration &&
        sameSelection(fresh, prepareSeed(player, fresh.mode, fresh.requestId)),
      expired: () => { if (mounted) select(mode) },
    }
    try {
      await send(attempt)
    } finally {
      sent = false
    }
  }

  const clock = (ms: number) => Math.floor(ms / 60000) + ':' + String(Math.floor(ms / 1000) % 60).padStart(2, '0')
</script>

<div class="room-start" role="group" aria-label={t('Создать комнату')} aria-busy={busy} bind:this={panel}>
  {#if options.length > 1}
    <Choice title={t('Что добавить в комнату')} hint={t('Доступ по приглашению')} value={mode} {options} onchange={select} wide />
  {:else}
    <b>{t('Пустая комната')}</b>
    <span>{t('Доступ по приглашению')}</span>
  {/if}
  <div class="selection" aria-live="polite">
    {#if first}
      <Cover url={first.cover_url} size={40} source={first.ref} />
      <div class="track">
        <strong>{[first.artist, first.title].filter(Boolean).join(' — ') || first.ref}</strong>
        <span>{selected.pos + 1} / {selected.tracks.length} · {clock(selected.positionMs)} · {selected.playing ? t('Играет') : t('На паузе')}</span>
      </div>
    {/if}
    {#if all.skipped > 0 && mode !== 'current'}
      <p>{t('Локальные и недоступные треки останутся на устройстве. Пропущено {n}.', { n: all.skipped })}</p>
    {/if}
    {#if selected.tooLong}
      <p>{t('В комнате поместится до {n} треков. Выбери другой вариант.', { n: ROOM_QUEUE_MAX })}</p>
    {/if}
    {#if changed}<p>{t('Очередь изменилась. Проверь её перед отправкой.')}</p>{/if}
  </div>
  {#if selected.tracks.length > 1}
    <details>
      <summary>{t('Состав очереди')}</summary>
      <ol start={page * pageSize + 1}>
        {#each selected.tracks.slice(page * pageSize, (page + 1) * pageSize) as tr, i}
          <li aria-current={page * pageSize + i === selected.pos ? 'true' : undefined}>{[tr.artist, tr.title].filter(Boolean).join(' — ') || tr.ref}</li>
        {/each}
      </ol>
      {#if selected.tracks.length > pageSize}
        <div class="steps">
          <IconButton icon="chevronLeft" label={t('Назад')} disabled={!page} onclick={() => page--} />
          <span>{page + 1} / {Math.ceil(selected.tracks.length / pageSize)}</span>
          <IconButton icon="chevronRight" label={t('Далее')} disabled={(page + 1) * pageSize >= selected.tracks.length} onclick={() => page++} />
        </div>
      {/if}
    </details>
  {/if}
  <div class="actions">{@render actions(submit, busy || sent || selected.tooLong)}</div>
</div>

<style>
  .room-start {
    width: min(100%, 42rem);
    min-width: 0;
    margin-inline: auto;
    display: grid;
    grid-template-columns: minmax(0, 1fr);
    gap: 12px;
    padding: 16px;
    border-radius: var(--radius-l);
    border: 1px solid var(--card-line);
    background: var(--plate);
    color: var(--text);
    font-size: calc(14px * var(--fs, 1));
    overflow-wrap: anywhere;
  }
  .selection, .actions, .steps {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 8px;
  }
  .selection:empty { display: none; }
  .track { min-width: 0; flex: 1; display: grid; gap: 4px; }
  strong, b, [aria-current] { font-weight: 600; }
  span, p, li { color: var(--text-2); line-height: 1.45; }
  p { flex-basis: 100%; margin: 0; }
  ol { margin-block: 8px; padding-inline-start: 3em; }
  summary { cursor: pointer; padding-block: 6px; }
  li[aria-current] { color: var(--text); }
  .steps { justify-content: center; font-variant-numeric: tabular-nums; }
  .actions { justify-content: flex-end; }
</style>
