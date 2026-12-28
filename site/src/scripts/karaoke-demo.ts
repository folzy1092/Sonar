import { lineLook } from '../../../windows/src/lyrics/core/motion'
import { demoLines, lineSeconds, lyricFrame } from '../lib/karaoke-demo'
import { clock } from '../lib/transition-demo'

/** Одна шкала времени управляет словами, строками и прогрессом. Звука у примера нет. */
export function setupKaraoke(root: HTMLElement) {
  const lines = Array.from(root.querySelectorAll<HTMLElement>('blockquote p'))
  const spans = lines.map(line => Array.from(line.querySelectorAll<HTMLElement>('span')))
  const cues = demoLines(lines.map(line => line.textContent!.trim()))
  const block = root.querySelector<HTMLElement>('blockquote')!
  const stamp = root.querySelector<HTMLOutputElement>('output')!
  const toggle = root.querySelector<HTMLButtonElement>('[data-play]')!
  const reduced = matchMedia('(prefers-reduced-motion: reduce)')
  let showing = false
  let playing = !reduced.matches
  let active = -1
  let elapsed = reduced.matches ? lineSeconds * 1.55 : 0
  let frame = 0
  let last = 0

  function center() {
    const line = lines[active]
    block.style.transform = 'translateY(' + (-line.offsetTop - line.offsetHeight / 2) + 'px)'
  }

  function draw() {
    const { index, position, total, fills } = lyricFrame(cues, elapsed)
    if (index !== active) {
      active = index
      lines.forEach((line, i) => {
        const look = lineLook('normal', 'normal', i - index, true, false, reduced.matches)
        line.style.opacity = String(look.opacity)
        line.style.transition = reduced.matches ? 'none' : look.transition
        line.classList.toggle('active', i === index)
      })
      center()
    }
    fills.forEach((f, i) => {
      const value = (f * 100).toFixed(1) + '%'
      const style = spans[index][i].style
      if (style.getPropertyValue('--fill') !== value) style.setProperty('--fill', value)
    })
    const label = clock(position) + ' / ' + clock(total)
    if (stamp.value !== label) stamp.value = label
    root.style.setProperty('--progress', String(position / total))
  }

  function tick(now: number) {
    if (last) elapsed += (now - last) / 1000
    last = now
    draw()
    frame = requestAnimationFrame(tick)
  }

  function sync() {
    cancelAnimationFrame(frame)
    last = 0
    if (playing && showing && !document.hidden) frame = requestAnimationFrame(tick)
    root.classList.toggle('running', playing)
    toggle.setAttribute('aria-label', playing ? toggle.dataset.pause! : toggle.dataset.play!)
  }

  toggle.addEventListener('click', () => { playing = !playing; sync() })
  for (const b of root.querySelectorAll<HTMLButtonElement>('[data-step]')) {
    b.addEventListener('click', () => {
      elapsed = ((active + Number(b.dataset.step) + lines.length) % lines.length) * lineSeconds
      last = 0
      draw()
    })
  }
  reduced.addEventListener('change', () => {
    if (reduced.matches) playing = false
    active = -1
    draw()
    sync()
  })
  document.addEventListener('visibilitychange', sync)
  root.classList.add('interactive')
  draw()
  sync()
  new ResizeObserver(center).observe(block)
  new IntersectionObserver(([entry]) => { showing = entry.isIntersecting; sync() }).observe(root)
}
