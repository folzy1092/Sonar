// Порядок совпадает с z-index приложения. Модальный HTML dialog браузер помещает выше всех слоёв.
const levels = { menu: 58, recap: 59, quick: 67, sheet: 71, confirm: 73 }
type Options = {
  kind: keyof typeof levels
  back: () => void
  first?: string
  keys?: (e: KeyboardEvent) => void
}
interface Layer extends Options { node: HTMLElement; opener: HTMLElement | null }
const layers: Layer[] = []
const tabbable = 'button:enabled,input:enabled:not([type=hidden]),textarea:enabled,select:enabled,a[href],[tabindex]'
function controls(node: HTMLElement) {
  return [...node.querySelectorAll<HTMLElement>(tabbable)].filter(el =>
    el.tabIndex >= 0 && !el.closest('[inert],[hidden]') && el.getClientRects().length)
}

function front() {
  let top: Layer | undefined
  for (const layer of layers) {
    if (!layer.node.isConnected || layer.node.closest('[inert]')) continue
    if (!top || levels[layer.kind] >= levels[top.kind]) top = layer
  }
  return top
}

const nativeDialog = () => document.querySelector<HTMLDialogElement>('dialog:modal')
export const hasLayer = () => !!front() || !!nativeDialog()
export const ownsLayer = (node: HTMLElement) => front()?.node === node && !nativeDialog()
export const allowQuickOpen = () => !nativeDialog() && levels[front()?.kind ?? 'menu'] <= levels.quick

/** Боковая кнопка не должна одновременно уводить со страницы под меню. */
export function backLayer() {
  const dialog = nativeDialog()
  if (dialog) {
    if (dialog.dispatchEvent(new Event('cancel', { cancelable:true }))) dialog.close()
    return true
  }
  const top = front()
  if (!top) return false
  top.back()
  return true
}

function onKey(e: KeyboardEvent) {
  if (e.isComposing || e.defaultPrevented) return
  const top = front()
  if (!top || nativeDialog()) return
  const { node, kind } = top
  const active = document.activeElement as HTMLElement | null
  // Вложенный список SonarSelect сам закрывается первым.
  if (kind !== 'quick' && active?.closest('[role=listbox]') && node.contains(active)) return
  if (e.key === 'Escape') {
    e.preventDefault()
    e.stopImmediatePropagation()
    if (!e.repeat) top.back()
    return
  }
  top.keys?.(e)
  if (e.defaultPrevented) return
  const tab = e.key === 'Tab'
  if (kind === 'quick' && tab && active instanceof HTMLInputElement && node.contains(active)) return
  if (!tab && (kind !== 'menu' || active instanceof HTMLInputElement || !['ArrowDown','ArrowUp','Home','End'].includes(e.key))) return
  const rows = controls(node)
  e.preventDefault()
  e.stopImmediatePropagation()
  if (!rows.length) return
  const index = active ? rows.indexOf(active) : -1
  const reverse = e.key === 'ArrowUp' || (tab && e.shiftKey)
  const next = index === -1 ? (reverse ? rows.length - 1 : 0) : e.key === 'Home' ? 0 : e.key === 'End' ? rows.length - 1 :
    (index + (reverse ? -1 : 1) + rows.length) % rows.length
  rows[next].focus()
}

/** Один обработчик для всех открытых слоёв. При замене окна его фокус не возвращается за новым окном. */
export function focusLayer(node: HTMLElement, options: Options) {
  const opener = document.activeElement instanceof HTMLElement ? document.activeElement : null
  const layer: Layer = { node, opener, ...options }
  if (!layers.length) window.addEventListener('keydown', onKey, true)
  layers.push(layer)
  queueMicrotask(() => {
    if (!ownsLayer(node) || node.contains(document.activeElement)) return
    const first = layer.first === ':scope' ? node : layer.first ? node.querySelector<HTMLElement>(layer.first) : null
    ;(first ?? controls(node)[0] ?? node).focus({ preventScroll:true })
  })
  return {
    destroy() {
      layers.splice(layers.indexOf(layer),1)
      if (!layers.length) window.removeEventListener('keydown', onKey, true)
      for (const other of layers) if (node.contains(other.opener)) other.opener = layer.opener
      const opener = layer.opener
      if (!opener || !opener.isConnected || opener.closest('[inert]') || nativeDialog()) return
      const top = front()
      if (top && !top.node.contains(opener)) return
      if (document.activeElement === document.body || node.contains(document.activeElement)) opener.focus({ preventScroll:true })
    },
  }
}
