import { readonly, writable } from 'svelte/store'
// Порядок совпадает с z-index приложения. Модальный HTML dialog браузер помещает выше всех слоёв.
const levels = { popover: 57, menu: 58, recap: 59, quick: 67, sheet: 71, confirm: 73 }
type Options = {
  kind: keyof typeof levels
  back: () => void
  first?: string
  keys?: (e: KeyboardEvent) => void
  anchor?: HTMLElement
  /** Outside dismiss closes the entire menu; Back/Esc may only leave its nested view. */
  dismiss?: () => void
}
interface Layer extends Options { node: HTMLElement; opener: HTMLElement | null }
const layers: Layer[] = []
const depth = writable(0)
/** Registered layers can consume Back even on the first route. */
export const layerDepth = readonly(depth)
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

const nativeDialog = () => document.activeElement?.closest<HTMLDialogElement>('dialog:modal') ??
  document.querySelector<HTMLDialogElement>('dialog:modal')

/** Svelte can detach the dialog before onDestroy, when native close() no longer restores focus. */
export function openFocusDialog(dialog: HTMLDialogElement) {
  const active = document.activeElement
  const parent = layers.findLast(layer => layer.node.contains(active))
  const candidates = [active, parent?.opener]
  dialog.showModal()
  return () => {
    dialog.close()
    if (document.activeElement !== document.body && !dialog.contains(document.activeElement)) return
    const top = nativeDialog() ?? front()?.node
    const target = candidates.find((el): el is HTMLElement => el instanceof HTMLElement && el !== document.body &&
      el.isConnected && !el.closest('[inert],[hidden]') && (!top || top.contains(el)))
    target?.focus({ preventScroll:true })
  }
}
export const hasLayer = () => !!front() || !!nativeDialog()
export const ownsLayer = (node: HTMLElement) => front()?.node === node && !nativeDialog()
export const allowQuickOpen = () => !nativeDialog() && levels[front()?.kind ?? 'menu'] <= levels.quick

/** Боковая кнопка не должна одновременно уводить со страницы под меню. */
export function backLayer() {
  const dialog = nativeDialog()
  if (dialog) {
    const active = document.activeElement
    if (active?.closest('[role=listbox]') && dialog.contains(active) &&
        !active.dispatchEvent(new KeyboardEvent('keydown', { key:'Escape', bubbles:true, cancelable:true }))) return true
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
  // A non-modal popover lets Tab reach its neighbouring controls.
  if (kind === 'popover') return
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

// Keep the panel open for the entire outside gesture. Preventing pointerdown alone
// does not cancel the click; closing early lets the control underneath start playback.
let outsideGuard: AbortController | undefined
function onPointerDown(e: PointerEvent) {
  if (!e.isPrimary || e.button !== 0) return
  outsideGuard?.abort()
  const top = front()
  if (!top || nativeDialog()) return
  const dismiss = top.dismiss ?? (top.kind === 'popover' ? top.back : undefined)
  if (!dismiss) return
  const path = e.composedPath()
  if (path.includes(top.node) || (top.anchor && path.includes(top.anchor))) return
  const swallow = (ev: Event) => { ev.preventDefault(); ev.stopImmediatePropagation() }
  swallow(e)
  const id = e.pointerId
  const guard = outsideGuard = new AbortController()
  guard.signal.addEventListener('abort', () => { if (outsideGuard === guard) outsideGuard = undefined }, {once:true})
  const capture = { capture:true, signal:guard.signal }
  const done = () => guard.abort()
  const same = (ev: PointerEvent) => ev.pointerId === id
  window.addEventListener('pointerup', ev => {
    if (!same(ev)) return
    swallow(ev)
    // A drag need not synthesize click. Never retain a guard across a new gesture.
    const expiry = setTimeout(done, 750)
    guard.signal.addEventListener('abort', () => clearTimeout(expiry), {once:true})
  }, capture)
  window.addEventListener('click', ev => {
    if (!ev.detail || (ev instanceof PointerEvent && !same(ev))) return
    swallow(ev)
    done()
    if (top === front() && !nativeDialog()) dismiss()
  }, capture)
  window.addEventListener('pointercancel', ev => { if (same(ev)) done() }, capture)
  window.addEventListener('pointerdown', ev => { if (same(ev)) done() }, capture)
  // Do not drop a held gesture on blur: its click can arrive after focus returns.
}

/** Один обработчик для всех открытых слоёв. При замене окна его фокус не возвращается за новым окном. */
export function focusLayer(node: HTMLElement, options: Options) {
  const opener = options.anchor ?? (document.activeElement instanceof HTMLElement ? document.activeElement : null)
  const layer: Layer = { node, opener, ...options }
  if (!layers.length) {
    window.addEventListener('keydown', onKey, true)
    window.addEventListener('pointerdown', onPointerDown, true)
  }
  layers.push(layer)
  depth.set(layers.length)
  queueMicrotask(() => {
    if (!ownsLayer(node) || node.contains(document.activeElement)) return
    const first = layer.first === ':scope' ? node : layer.first ? node.querySelector<HTMLElement>(layer.first) : null
    ;(first ?? controls(node)[0] ?? node).focus({ preventScroll:true })
  })
  return {
    destroy() {
      layers.splice(layers.indexOf(layer),1)
      depth.set(layers.length)
      if (!layers.length) {
        window.removeEventListener('keydown', onKey, true)
        window.removeEventListener('pointerdown', onPointerDown, true)
      }
      for (const other of layers) if (node.contains(other.opener)) other.opener = layer.opener
      const opener = layer.opener
      if (!opener || !opener.isConnected || opener.closest('[inert]') || nativeDialog()) return
      const top = front()
      if (top && !top.node.contains(opener)) return
      if (document.activeElement === document.body || node.contains(document.activeElement)) opener.focus({ preventScroll:true })
    },
  }
}
