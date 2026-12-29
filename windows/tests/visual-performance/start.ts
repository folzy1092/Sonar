import '../../src/app.css'
import { mount, unmount } from 'svelte'
import SonarField from '../../src/components/SonarField.svelte'
import Wave from '../../src/player/Wave.svelte'

const counts = { home: 0, wave: 0, homePaint: 0, wavePaint: 0 }
const raf = window.requestAnimationFrame.bind(window)
// Count actual scheduled callbacks, not just draw calls: previously hidden canvases
// still consumed callbacks. Only the two production visual loops are mounted here.
window.requestAnimationFrame = (fn: FrameRequestCallback) => raf(ts => {
  if (fn.name === 'loop') counts.home++
  if (fn.name === 'draw') counts.wave++
  fn(ts)
})
const clear = CanvasRenderingContext2D.prototype.clearRect
CanvasRenderingContext2D.prototype.clearRect = function (x, y, w, h) {
  if (this.canvas.closest('#hero')) counts.homePaint++
  if (this.canvas.closest('#wave')) counts.wavePaint++
  clear.call(this, x, y, w, h)
}
const shell = document.querySelector<HTMLElement>('#shell')!
const home = mount(SonarField, { target: document.querySelector('#hero')! })
const wave = mount(Wave, { target: document.querySelector('#wave')! })
let hidden = false
Object.defineProperty(document, 'hidden', { configurable: true, get: () => hidden })
Object.assign(window, { visualPerf: {
  counts: () => ({ ...counts }),
  state: (state: 'visible' | 'offscreen' | 'inert' | 'idle' | 'hidden') => {
    shell.style.transform = state === 'offscreen' ? 'translateY(2000px)' : ''
    shell.inert = state === 'inert'
    document.documentElement.classList.toggle('idle', state === 'idle')
    hidden = state === 'hidden'
    document.dispatchEvent(new Event('visibilitychange'))
  },
  destroy: async () => { await unmount(home); await unmount(wave) },
} })
