// Фокус принадлежит самому результату, а не его номеру в ещё пополняющейся выдаче.
import { tick } from 'svelte'
import { trackMenu } from './menu.svelte'
import { captureLibraryScope } from './library-scope'
import { offline } from './offline.svelte'
import { toast } from './toast.svelte'
import { t } from './i18n.svelte'
import { player } from '../player/player.svelte'
import { errorText, type Track } from './api'
import type { SearchPosition } from '../app/search.svelte'

type Params = { place: SearchPosition; tracks: Track[]; extra: object }
const selector = '[data-search-key]'

export function searchResults(node: HTMLElement, initial: Params) {
  const scroll = node.closest<HTMLElement>('.scroll')
  const current = captureLibraryScope()
  const listeners = new AbortController()
  const events = { capture: true, signal: listeners.signal }
  let { place, tracks } = initial
  let restoring = !!place.key || place.top > 0
  let hold: { x: number; y: number; pointer: number; timer: number } | null = null
  let held: HTMLElement | null = null
  const rows = () => [...node.querySelectorAll<HTMLElement>(selector)]
  const hit = (e: Event) => e.target instanceof Element ? e.target.closest<HTMLElement>(selector) : null
  const track = (row: HTMLElement) => tracks.find(t => row.dataset.searchKey === 'track:' + t.ref)

  function remember(row: HTMLElement | null) {
    restoring = false
    place.key = row?.dataset.searchKey
    place.top = scroll?.scrollTop ?? 0
    place.left = row?.parentElement?.scrollLeft ?? 0
  }

  async function restore() {
    await tick()
    if (!restoring || !current() || !node.isConnected || listeners.signal.aborted) return
    const found = rows().find(r => r.dataset.searchKey === place.key)
    // В объединённом поиске нужный сервис может ответить позже остальных.
    if (place.key && !found) return
    if (scroll) scroll.scrollTop = place.top
    if (found && (document.activeElement === document.body || document.activeElement?.closest('[data-route-history]'))) {
      if (found.parentElement) found.parentElement.scrollLeft = place.left
      found.focus({ preventScroll: true })
      const rect = found.getBoundingClientRect(), area = scroll?.getBoundingClientRect()
      if (area && (rect.bottom <= area.top || rect.top >= area.bottom)) found.scrollIntoView({ block:'nearest' })
    }
    restoring = false
  }

  function stop() {
    if (hold) window.clearTimeout(hold.timer)
    hold = null
  }

  node.addEventListener('focusin', e => remember(hit(e)), events)
  scroll?.addEventListener('scroll', e => {
    stop()
    if (restoring) return
    if (e.target === scroll) place.top = scroll.scrollTop
    else if (e.target instanceof HTMLElement && place.key && node.contains(e.target)) {
      const selected = rows().find(row => row.dataset.searchKey === place.key)
      if (selected?.parentElement === e.target) place.left = e.target.scrollLeft
    }
  }, events)
  scroll?.addEventListener('wheel', () => { restoring = false; stop() }, events)
  node.addEventListener('keydown', e => {
    const row = hit(e)
    if (!row || row !== e.target || e.ctrlKey || e.altKey || e.metaKey || e.isComposing) return
    if (!e.shiftKey && (e.key === 'ArrowDown' || e.key === 'ArrowUp')) {
      const list = rows()
      const i = list.indexOf(row) + (e.key === 'ArrowDown' ? 1 : -1)
      const target = i < 0 ? document.querySelector<HTMLElement>('[data-music-query]') : list[i]
      if (target) { e.preventDefault(); e.stopPropagation(); target.focus() }
      return
    }
    const item = track(row)
    if (!item || !current()) return
    const menu = e.key === 'ContextMenu' || (e.shiftKey && e.key === 'F10')
    if (!menu && !(e.shiftKey && e.key === 'Enter')) return
    e.preventDefault()
    e.stopPropagation()
    if (e.repeat) return
    if (menu) trackMenu.openAt({ track: item }, row)
    else if (item.available && offline.allows(item)) {
      void player.addToQueue([item], false).then(() => {
        if (current()) toast.show(t('В очереди: {title}', {title: item.title}))
      }).catch(error => { if (current()) toast.show(errorText(error)) })
    }
  }, events)
  node.addEventListener('pointerdown', e => {
    stop()
    held = null
    const row = hit(e)
    if (!row || !e.isPrimary || e.button !== 0) return
    remember(row)
    if (!track(row) || (e.target instanceof Element && e.target.closest('button, a, input, [role="link"]'))) return
    const timer = window.setTimeout(() => {
      hold = null
      const item = track(row)
      if (!item || !current() || !row.isConnected) return
      held = row
      trackMenu.openAt({ track: item }, row)
    }, 520)
    hold = { x:e.clientX, y:e.clientY, pointer:e.pointerId, timer }
  }, events)
  window.addEventListener('pointermove', e => {
    if (hold?.pointer === e.pointerId && Math.hypot(e.clientX - hold.x, e.clientY - hold.y) > 8) stop()
  }, events)
  for (const name of ['pointerup', 'pointercancel']) window.addEventListener(name, stop, events)
  // Нажатие на строку снимает фокус с поля поиска. Отменяем только уход из окна.
  window.addEventListener('blur', stop, { signal: listeners.signal })
  node.addEventListener('contextmenu', stop, events)
  node.addEventListener('click', e => {
    if (held && hit(e) === held && e.detail > 0) {
      held = null
      e.preventDefault()
      e.stopPropagation()
    }
  }, events)
  void restore()
  return {
    update(next: Params) {
      if (place !== next.place) { place = next.place; restoring = false }
      tracks = next.tracks
      void restore()
    },
    destroy() {
      stop()
      listeners.abort()
      if (trackMenu.anchor && node.contains(trackMenu.anchor)) trackMenu.close()
    },
  }
}
