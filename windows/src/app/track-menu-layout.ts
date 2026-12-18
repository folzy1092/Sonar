import { menuPosition, type MenuEdges } from '../lib/track-menu-position'

/** One placement session per opening, across all levels and asynchronous list updates. */
export function bindMenuLayout(node: HTMLElement, anchor: HTMLElement | null, x: number, y: number, useAnchorRect: boolean, lostAnchor: () => void) {
  let edges: MenuEdges | undefined
  const viewport = window.visualViewport
  const measure = () => {
    if (anchor && !anchor.isConnected) { lostAnchor(); return }
    const box = {left: viewport?.offsetLeft ?? 0, top: viewport?.offsetTop ?? 0, width: viewport?.width ?? innerWidth, height: viewport?.height ?? innerHeight}
    const r = useAnchorRect ? anchor?.getBoundingClientRect() : undefined
    const origin = r ? {left:r.left, right:r.right, top:r.top-4, bottom:r.bottom+4} : {left:x,right:x,top:y,bottom:y}
    node.style.width = Math.max(0,Math.min(268,box.width-16))+'px'
    const body = node.querySelector<HTMLElement>('.scroll')
    const content = node.querySelector<HTMLElement>('.contents')
    // offsetHeight is the layout height; the entrance animation does not affect it.
    const desired = node.offsetHeight - (body?.offsetHeight ?? 0) + (content?.offsetHeight ?? 0)
    const p = menuPosition(box, origin, desired, edges)
    edges = p
    node.style.left=p.left+'px'; node.style.top=p.top+'px'; node.style.maxHeight=p.maxHeight+'px'
    node.style.visibility='visible'
  }
  const resize = new ResizeObserver(measure)
  resize.observe(node)
  if (anchor) resize.observe(anchor)
  let observed: Element | null = null
  const sync = () => {
    const inner = node.querySelector('.contents')
    if (inner !== observed) {
      if (observed) resize.unobserve(observed)
      if (inner) resize.observe(inner)
      observed=inner
    }
    measure()
  }
  const content = new MutationObserver(sync)
  content.observe(node,{childList:true,subtree:true,characterData:true})
  const removed = anchor ? new MutationObserver(() => { if (!anchor.isConnected) lostAnchor() }) : null
  removed?.observe(document.body,{childList:true,subtree:true})
  window.addEventListener('resize',measure); window.addEventListener('scroll',measure,true)
  viewport?.addEventListener('resize',measure); viewport?.addEventListener('scroll',measure)
  sync()
  return () => {
    content.disconnect(); resize.disconnect(); removed?.disconnect()
    window.removeEventListener('resize',measure); window.removeEventListener('scroll',measure,true)
    viewport?.removeEventListener('resize',measure); viewport?.removeEventListener('scroll',measure)
    node.style.visibility='hidden'
  }
}
