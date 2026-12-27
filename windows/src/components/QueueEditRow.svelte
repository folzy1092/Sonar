<script lang="ts">
  import { onDestroy } from 'svelte'
  import Icon from './Icon.svelte'
  import TrackRow from './TrackRow.svelte'
  import { t } from '../lib/i18n.svelte'
  import { player } from '../player/player.svelte'
  import type { QueueEntry } from '../player/queue-view'
  import type { QueueSelection } from '../player/queue-selection.svelte'

  let { editor, entry }: { editor: QueueSelection; entry: QueueEntry } = $props()
  const editing = $derived(editor.enabled && editor.eligible.has(entry.id))
  const selected = $derived(editor.selected.has(entry.id))
  const over = $derived(editor.target?.target === entry.id)
  let frame = 0
  let pointer: number | null = null
  let x = 0, y = 0

  function cancel() {
    if (pointer === null) return
    cancelAnimationFrame(frame)
    pointer = null
    editor.target = null
  }
  onDestroy(cancel)

  function start(e: PointerEvent & { currentTarget: HTMLButtonElement }) {
    if (e.button !== 0 || !e.isPrimary || pointer !== null) return
    const box = e.currentTarget.closest<HTMLElement>('[data-queue-scroll]')
    if (!box) return
    pointer = e.pointerId
    x = e.clientX
    y = e.clientY
    e.currentTarget.setPointerCapture(pointer)
    const update = () => {
      if (!editing || !selected || !editor.canEdit) return cancel()
      const rect = box.getBoundingClientRect()
      const top = Math.max(0, rect.top) + (box.querySelector('.queue-tools.active')?.clientHeight ?? 0)
      const bottom = Math.min(innerHeight, rect.bottom)
      const edge = Math.min(52, (bottom - top) / 4)
      const delta = y < top + edge ? y - top - edge : y > bottom - edge ? y - bottom + edge : 0
      if (x >= rect.left && x <= rect.right && delta) box.scrollTop += Math.max(-16, Math.min(16, delta * .28))
      const row = document.elementFromPoint(x, y)?.closest<HTMLElement>('[data-queue-entry]')
      const target = Number(row?.dataset.queueEntry)
      if (row && box.contains(row) && !editor.selected.has(target) && editor.mutable.has(target)) {
        const bounds = row.getBoundingClientRect()
        const after = y > bounds.top + bounds.height / 2
        if (editor.target?.target !== target || editor.target.after !== after) editor.target = { target, after }
      } else editor.target = null
      frame = requestAnimationFrame(update)
    }
    update()
  }

  function finish(e: PointerEvent) {
    if (pointer !== e.pointerId) return
    const target = editor.target
    cancel()
    if (target) editor.apply(target)
  }

  function key(e: KeyboardEvent) {
    if (e.key === 'Escape') return cancel()
    if (e.key !== 'ArrowUp' && e.key !== 'ArrowDown') return
    e.preventDefault()
    const after = e.key === 'ArrowDown'
    const list = [...editor.mutable]
    if (!after) list.reverse()
    const target = list.slice(list.findLastIndex(id => editor.selected.has(id)) + 1).find(id => !editor.selected.has(id))
    if (target !== undefined) editor.apply({ target, after })
  }
</script>

<div data-queue-selection-keys={editing ? "" : undefined} data-queue-entry={entry.id} class:editing class:before={over && !editor.target?.after} class:after={over && editor.target?.after}>
  <TrackRow track={entry.track} variant="queue" queueEntry={entry} queueAt={entry.pos > player.pos ? entry.pos - player.pos - 1 : undefined}
    selecting={editing} {selected} onselect={shift => editor.toggle(entry.id, shift)} onplay={() => player.playPos(entry.pos, entry.id)} />
  {#if editing && selected && editor.canEdit}
    <button aria-label={t('Переместить выделенные треки')} title={t('Можно перетащить')} aria-keyshortcuts="ArrowUp ArrowDown"
      onpointerdown={start} onpointermove={e => { if (pointer === e.pointerId) { x = e.clientX; y = e.clientY } }}
      onpointerup={finish} onlostpointercapture={cancel} onpointercancel={cancel} onkeydown={key}>
      <Icon name="sort" size={17} />
    </button>
  {/if}
</div>

<style>
  .editing { display: grid; grid-template-columns: minmax(0, 1fr) auto; align-items: center; }
  .before { box-shadow: inset 0 2px var(--accent); }
  .after { box-shadow: inset 0 -2px var(--accent); }
  button {
    touch-action: none;
    cursor: grab;
    display: grid;
    place-items: center;
    width: var(--ctl-m);
    min-height: var(--ctl-m);
    color: var(--text-2);
    border-radius: 999px;
  }
  button:hover, button:focus-visible { color: var(--text); background: var(--hover); }
  button:active { cursor: grabbing; }
</style>
