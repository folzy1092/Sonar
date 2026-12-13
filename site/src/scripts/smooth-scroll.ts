// Плавная прокрутка колесом мыши (Lenis): без рывков по ступеням колеса, с лёгкой инерцией.
// Только для мыши и без «меньше движения»: на телефоне и тачпаде прокрутка и так плавная, там её не трогаем.
import Lenis from 'lenis'
import 'lenis/dist/lenis.css'

export function initSmoothScroll(): void {
  if (!window.matchMedia('(pointer: fine)').matches) return
  if (window.matchMedia('(prefers-reduced-motion: reduce)').matches) return

  // Якорные ссылки (#shots и т. п.) едут плавно с отступом под шапку, как `scroll-padding-top` в global.css
  const header = parseFloat(getComputedStyle(document.documentElement).getPropertyValue('--header-h')) || 64
  const lenis = new Lenis({ lerp: 0.25, anchors: { offset: -(header + 16) } })

  const frame = (time: number) => {
    lenis.raf(time)
    requestAnimationFrame(frame)
  }
  requestAnimationFrame(frame)
}
