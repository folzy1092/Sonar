/** У прямого файла в WKWebView currentTime вначале опережает данные в Web Audio,
 * затем ненадолго останавливается. У MediaSource другой путь и такой паузы нет.
 * Измеряем отставание на уже запущенном файле без дополнительных таймеров. */
export class MacFileClock {
  // До первого замера. На 44,1/48 кГц в графе первые данные пришли через 355–397 мс.
  private lead = 0.36

  delay(el: Pick<HTMLAudioElement, 'currentSrc'>): number {
    return /^https?:/.test(el.currentSrc) ? this.lead : 0
  }

  observe(el: HTMLAudioElement, clock: () => number | undefined) {
    let start: number | undefined
    const reset = () => { start = undefined }
    for (const type of ['pause', 'seeking', 'waiting', 'emptied', 'ratechange']) el.addEventListener(type, reset)
    el.addEventListener('playing', () => {
      reset()
      const now = clock()
      if (now !== undefined && el.playbackRate === 1 && el.currentTime < 0.05 && /^https?:/.test(el.currentSrc)) {
        start = now - el.currentTime
      }
    })
    el.addEventListener('timeupdate', () => {
      if (start === undefined) return
      const now = clock()
      if (now === undefined) return reset()
      const age = now - start
      if (age < 0.9) return
      reset()
      if (age > 2 || el.readyState < 3 || el.paused || el.seeking) return
      const lag = age - el.currentTime
      if (lag >= -0.05 && lag <= 0.45) this.lead = lag < 0.1 ? 0 : lag
    })
  }
}
