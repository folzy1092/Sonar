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

  // Главная: герой, «Интерфейс», «Возможности», Sonar Deep и «Скачать» — главы. Один поворот колеса (даже на пару
  // пикселей) = переход к следующей главе вверх или вниз, плавно; пока едет — колесо не считается. Внутри длинной главы
  // (заметно выше экрана, сейчас «Возможности») колесо листает как обычно, а на её краю (низ главы у низа экрана) следующий поворот — переход.
  const chapters = document.getElementById('shots') ? Array.from(document.querySelectorAll<HTMLElement>('main > section')) : []
  if (chapters.length) {
    const EPS = 8
    const JUMP_MS = 850
    const GESTURE_GAP = 140 // пауза между поворотами колеса, после которой начинается новый жест (инерция тачпада — один)
    let lockUntil = 0 // пока едет переход, колесо не считается
    let lastWheel = 0

    // Места остановки сверху вниз и свободные зоны длинных глав: от начала главы до её конца по низу экрана.
    const stops = () => {
      const vh = window.innerHeight
      const points: number[] = []
      const free: Array<[number, number]> = []
      chapters.forEach((el, i) => {
        // герой — это верх страницы (над ним только отступ под шапку)
        const top = i === 0 ? 0 : Math.round(el.getBoundingClientRect().top + window.scrollY)
        points.push(top)
        const end = top + el.offsetHeight - vh
        if (end > top + vh * 0.3) {
          points.push(end)
          free.push([top, end])
        }
      })
      return { points: points.sort((x, y) => x - y), free }
    }

    window.addEventListener(
      'wheel',
      (e: WheelEvent) => {
        if (e.ctrlKey || e.deltaY === 0) return // щипок-масштаб и боковая прокрутка — не наши
        const now = performance.now()
        const moving = now < lockUntil
        const fresh = now - lastWheel > GESTURE_GAP
        lastWheel = now
        const down = e.deltaY > 0
        const y = window.scrollY
        const { points, free } = stops()
        // внутри длинной главы — обычная прокрутка, пока не дошли до её края в сторону движения
        const inside = free.some(([from, to]) => (down ? y >= from - EPS && y < to - EPS : y > from + EPS && y <= to + EPS))
        if (inside && !moving) return
        e.preventDefault()
        e.stopImmediatePropagation()
        if (moving || !fresh) return
        const target = down ? points.find((p) => p > y + EPS) : [...points].reverse().find((p) => p < y - EPS)
        if (target === undefined) return
        lockUntil = now + JUMP_MS + 100
        lenis.scrollTo(target, { duration: JUMP_MS / 1000, easing: (t) => 1 - Math.pow(1 - t, 3) })
      },
      { passive: false, capture: true },
    )
  }

  const frame = (time: number) => {
    lenis.raf(time)
    requestAnimationFrame(frame)
  }
  requestAnimationFrame(frame)
}
