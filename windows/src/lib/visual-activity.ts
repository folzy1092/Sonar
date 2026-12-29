/** A decorative canvas is worth scheduling only while it can be seen.
 * IntersectionObserver alone does not detect the main shell behind a fullscreen/settings overlay:
 * the shell is inert while covered. Suspend the loop itself, not just its draw call.
 * No audio clock depends on this helper. */
export function watchVisualActivity(el: Element, changed: (active: boolean) => void, enabled = true) {
  const root = document.documentElement
  let intersecting = false
  let active = false
  let stopped = false

  const refresh = () => {
    const next = !stopped && enabled && intersecting && !document.hidden &&
      !root.classList.contains('idle') && !el.closest('[inert]')
    if (next === active) return
    active = next
    changed(active)
  }

  const intersection = new IntersectionObserver(([entry]) => {
    intersecting = entry.isIntersecting
    refresh()
  })
  intersection.observe(el)
  const attributes = new MutationObserver(refresh)
  // Observe only the actual ancestors, not a document-wide subtree. The root
  // class toggles power saving; inert is used by App.svelte's modal shells.
  attributes.observe(root, { attributes: true, attributeFilter: ['class', 'inert'] })
  for (let ancestor: Element | null = el; ancestor && ancestor !== root; ancestor = ancestor.parentElement) {
    attributes.observe(ancestor, { attributes: true, attributeFilter: ['inert'] })
  }
  document.addEventListener('visibilitychange', refresh)

  return {
    setEnabled(on: boolean) {
      enabled = on
      refresh()
    },
    stop() {
      if (stopped) return
      stopped = true
      intersection.disconnect()
      attributes.disconnect()
      document.removeEventListener('visibilitychange', refresh)
      refresh()
    },
  }
}
