import { createDemo, clock } from '../lib/player-demo'
export function mountDemo(root: HTMLElement) {
  const d = createDemo()
  const el = (s: string) => root.querySelector<HTMLElement>(s)!
  const seek = root.querySelector<HTMLInputElement>('[data-seek]')!
  const dialog = root.querySelector('dialog')
  let timer: number | undefined
  let previousIndex = -1
  const render = () => {
    if (previousIndex !== d.index) {
      previousIndex = d.index
      el('[data-title]').textContent = d.track.title
      el('[data-artist]').textContent = d.track.artist
      const nextTitle = root.querySelector('[data-next-title]')
      if (nextTitle) nextTitle.textContent = d.next.title
      el('[data-duration]').textContent = clock(d.track.duration)
      seek.max = String(d.track.duration)
      for (const img of root.querySelectorAll<HTMLImageElement>('[data-bg],[data-avatar]')) img.hidden = Number(img.dataset.bg ?? img.dataset.avatar) !== d.index
      for (const img of root.querySelectorAll<HTMLImageElement>('[data-chip-cover]')) img.hidden = img.getAttribute('src') !== `/shots/cv-${d.next.art}.jpg`
      for (const b of root.querySelectorAll<HTMLElement>('[data-select]')) {
        if (Number(b.dataset.select) === d.index) b.setAttribute('aria-current', 'true')
        else b.removeAttribute('aria-current')
      }
    }
    seek.value = String(d.seconds)
    seek.setAttribute('aria-valuetext', clock(d.seconds))
    seek.style.setProperty('--progress', (d.seconds / d.track.duration * 100) + '%')
    el('[data-time]').textContent = clock(d.seconds)
    el('[data-play]').setAttribute('aria-label', (d.playing ? root.dataset.pause : root.dataset.start)!)
    el('[data-play-icon]').hidden = d.playing; el('[data-pause-icon]').hidden = !d.playing
    el('[data-like]').setAttribute('aria-pressed', String(d.liked))
    el('[data-heart]').hidden = d.liked; el('[data-heart-fill]').hidden = !d.liked
    if (!d.playing && timer !== undefined) { window.clearInterval(timer); timer = undefined }
    if (d.playing && timer === undefined) timer = window.setInterval(() => { d.tick(); render() }, 1000)
  }
  const pause = () => { d.pause(); render() }
  root.addEventListener('demo-hide', pause)
  root.addEventListener('click', e => {
    const btn = (e.target as Element).closest('button')
    if (!btn) return
    if (btn.hasAttribute('data-play')) {
      if (!d.playing && d.seconds === d.track.duration) d.seek(0)
      d.toggle()
    } else if (btn.hasAttribute('data-prev')) d.step(-1)
    else if (btn.hasAttribute('data-next')) d.step(1)
    else if (btn.hasAttribute('data-like')) d.like()
    else if (btn.hasAttribute('data-queue')) { dialog?.showModal(); return }
    else if (btn.dataset.select !== undefined) { d.select(Number(btn.dataset.select)); dialog?.close() }
    else return
    render()
  })
  seek.addEventListener('input', () => { d.seek(seek.valueAsNumber); render() })
  window.addEventListener('pagehide', pause)
  document.addEventListener('visibilitychange', () => { if (document.hidden) pause() })
  root.querySelectorAll<HTMLButtonElement | HTMLInputElement>(':disabled').forEach(control => { control.disabled = false })
  render()
}
