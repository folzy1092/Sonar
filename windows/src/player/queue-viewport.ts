// The three scroll surfaces have different heights. Keep their reading positions separate.
// Only the last viewport per surface lives in memory; no track collections, network or disk writes.
import { tick } from 'svelte'
import { QUEUE_WINDOW } from './queue-view'

type Surface = 'side' | 'full' | 'player'
type Anchor = { entry: number; offset: number }
type Viewport = { top: number; limit: number; anchor?: Anchor }
type Slot = { context: string | null; generation?: string; first?: number; next?: number; view: Viewport }
const slots = new Map<Surface, Slot>()

export function queueViewport(surface: Surface, context: string | null, ids: readonly number[], generation?: string): Viewport {
  const first = ids[0], next = ids[1], prev = slots.get(surface)
  // Playback allocates fresh occurrence IDs for a replacement queue (even from the same playlist).
  // Removing the first occurrence of this queue should not be mistaken for replacing the list.
  if (prev && prev.context === context && prev.generation === generation &&
    (prev.first === first || (first !== undefined && prev.next === first))) {
    prev.first = first
    prev.next = next
    return prev.view
  }
  const view = { top: 0, limit: QUEUE_WINDOW }
  slots.set(surface, { context, generation, first, next, view })
  return view
}

export function rememberQueueScroll(node: HTMLElement, initial: Viewport | null) {
  let view: Viewport | null = null, version = 0, ready = false, dirty = false, userScroll = false
  let timer: ReturnType<typeof setTimeout> | undefined, frame = 0

  function capture() {
    clearTimeout(timer)
    if (!view || !ready || !dirty || !node.isConnected) return
    dirty = false
    view.top = node.scrollTop
    delete view.anchor
    if (view.top <= 0) return
    const box = node.getBoundingClientRect(), scale = box.height / node.offsetHeight
    if (!(scale > 0) || box.width === 0) return
    // Hit-test only after scrolling settles or before leaving, never measure every row on scroll.
    // The top can be a section heading or inter-row gap. The next actual occurrence is equivalent.
    for (const dy of [24, 48, 80, 120]) {
      const row = document.elementFromPoint(box.left + box.width / 2, box.top + dy * scale)
        ?.closest<HTMLElement>('[data-queue-anchor]')
      if (!row || !node.contains(row)) continue
      const entry = Number(row.dataset.queueAnchor)
      if (!Number.isSafeInteger(entry)) continue
      view.anchor = { entry, offset: (row.getBoundingClientRect().top - box.top) / scale }
      break
    }
  }

  function scroll() {
    if (!view || !ready) return
    // A programmatic route change can destroy a detached node before scrollend/idle.
    // Keep at least the latest pixel position; never apply an anchor for a previous position.
    const top = node.scrollTop
    if (top !== view.top) { view.top = top; delete view.anchor }
    dirty = true
    clearTimeout(timer)
    timer = setTimeout(capture, 220)
  }

  function stopRestore() {
    // User input always wins over a delayed geometry correction.
    if (view && !ready) { ++version; cancelAnimationFrame(frame); frame = 0; ready = true }
  }

  function gesture() { stopRestore(); userScroll = true }
  function scrollEnded() {
    // Programmatic/fixed-step scrolls keep the cheap idle debounce. For a real gesture,
    // persist the settled row immediately, including when a route programmatically unmounts next.
    if (userScroll) { userScroll = false; capture() }
  }
  function beforeKey(e: KeyboardEvent) {
    stopRestore()
    if (node.contains(e.target as Node) && ['ArrowDown','ArrowUp','PageDown','PageUp','Home','End',' '].includes(e.key)) { userScroll = true; return }
    capture()
  }
  function beforePointer() { stopRestore(); capture() }

  function bind(next: Viewport | null) {
    capture()
    clearTimeout(timer)
    cancelAnimationFrame(frame); frame = 0
    view = next
    ready = dirty = userScroll = false
    const v = ++version
    if (!next) return
    const { top, anchor } = next
    void tick().then(() => {
      if (v !== version || !node.isConnected) return
      node.scrollTop = top
      const row = anchor && node.querySelector<HTMLElement>(`[data-queue-anchor="${anchor.entry}"]`)
      if (!row || !anchor || top === 0) { ready = true; return }
      // content-visibility initially estimates offscreen heights. Re-anchor the actual occurrence
      // while the restored rows get their layout, without retaining or mounting any extra rows.
      let tries = 0, settled = 0
      function align() {
        frame = 0
        if (v !== version || !node.isConnected) return
        if (!row?.isConnected || !anchor) { ready = true; return }
        const box = node.getBoundingClientRect(), scale = box.height / node.offsetHeight
        if (!(scale > 0)) { ready = true; return }
        const delta = (row.getBoundingClientRect().top - box.top) / scale - anchor.offset
        if (Math.abs(delta) > .75) { node.scrollTop += delta; settled = 0 }
        else settled++
        if (++tries < 6 && settled < 2) frame = requestAnimationFrame(align)
        else { ready = true; if (view) view.top = node.scrollTop }
      }
      frame = requestAnimationFrame(align)
    })
  }
  bind(initial)
  node.addEventListener('scroll', scroll, { passive: true })
  node.addEventListener('scrollend', scrollEnded)
  node.addEventListener('wheel', gesture, { passive: true })
  node.addEventListener('touchstart', gesture, { passive: true })
  // Capture the anchor before a click/shortcut unmounts the surface, even mid-scroll.
  document.addEventListener('pointerdown', beforePointer, true)
  document.addEventListener('keydown', beforeKey, true)
  return {
    update(next: Viewport | null) { if (next !== view) bind(next) },
    destroy() {
      capture()
      ++version
      clearTimeout(timer)
      cancelAnimationFrame(frame)
      node.removeEventListener('scroll', scroll)
      node.removeEventListener('scrollend', scrollEnded)
      node.removeEventListener('wheel', gesture)
      node.removeEventListener('touchstart', gesture)
      document.removeEventListener('pointerdown', beforePointer, true)
      document.removeEventListener('keydown', beforeKey, true)
    },
  }
}
