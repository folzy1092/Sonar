// Измеряем оба канала до и после одной и той же цепи. Эти ответвления
// работают, только пока открыт эквалайзер, и не соединены с выходом.
export function measureResponse(filters: BiquadFilterNode[], rate: number, samples = 256) {
  const top = Math.min(20000, rate / 2 - 1)
  const hz = Float32Array.from({length:samples}, (_, i) => 20 * Math.pow(top / 20, i / (samples - 1)))
  const db = new Float32Array(samples)
  const magnitude = new Float32Array(samples), phase = new Float32Array(samples)
  for (const filter of filters) {
    filter.getFrequencyResponse(hz, magnitude, phase)
    for (let i=0; i<samples; i++) {
      if (Number.isFinite(magnitude[i])) db[i] += 20 * Math.log10(Math.max(1e-6, magnitude[i]))
    }
  }
  return { hz, db, peak: Math.max(0, ...db), rate }
}

export function attenuation(peak: number, enabled: boolean, normalized: boolean) {
  return enabled && !normalized ? Math.pow(10, -Math.max(0, peak) / 20) : 1
}

// Сравниваем мощности, не поднимаем более тихую сторону. На паузе
// нечего измерять, поэтому переключение не предлагается.
export function matchedGains(original: number, filtered: number, preamp: number) {
  if (![original,filtered,preamp].every(Number.isFinite) || Math.min(original,filtered) < 1e-6) return null
  const ratio = Math.sqrt(filtered / original)
  return { dry: Math.min(1, ratio * preamp), wet: Math.min(preamp, 1 / ratio) }
}

function meter(ctx: BaseAudioContext, source: AudioNode) {
  // Частотное взвешивание для сравнения, без выдачи абсолютного значения LUFS.
  const bass = ctx.createBiquadFilter(), shelf = ctx.createBiquadFilter()
  bass.type = 'highpass'
  bass.frequency.value = 38
  bass.Q.value = -6
  shelf.type = 'highshelf'
  shelf.frequency.value = 1682
  shelf.gain.value = 4
  const split = ctx.createChannelSplitter(2)
  source.connect(bass).connect(shelf).connect(split)
  const meters = [0,1].map(i => {
    const node = ctx.createAnalyser()
    node.fftSize = 8192
    split.connect(node,i)
    return node
  })
  const frame = new Float32Array(meters[0].fftSize)
  return {
    power() {
      let sum = 0
      for (const node of meters) {
        node.getFloatTimeDomainData(frame)
        for (const x of frame) sum += x * x
      }
      return sum / frame.length
    },
    dispose() { source.disconnect(bass); bass.disconnect(); shelf.disconnect(); split.disconnect() },
  }
}

export class EqMonitor {
  readonly dry: GainNode
  readonly wet: GainNode
  private selected: 'dry' | 'wet' | null = null
  private levels: {dry:number; wet:number} | null = null
  private preamp = 1
  private stopReading?: () => void

  constructor(private ctx: BaseAudioContext, private input: AudioNode, private filtered: AudioNode, output: AudioNode) {
    this.dry = ctx.createGain()
    this.wet = ctx.createGain()
    this.dry.gain.value = 0
    input.connect(this.dry).connect(output)
    filtered.connect(this.wet).connect(output)
  }

  read(done: (ready:boolean) => void) {
    this.end()
    const dry = meter(this.ctx,this.input), wet = meter(this.ctx,this.filtered)
    let a = 0, b = 0, n = 0
    const timer = setInterval(() => {
      const x = dry.power(), y = wet.power()
      if (!matchedGains(x,y,1)) { a = b = n = 0; return }
      a += x; b += y
      if (++n < 4) return
      this.levels = matchedGains(a,b,this.preamp)
      this.stopReading?.()
      done(!!this.levels)
    },160)
    this.stopReading = () => {
      clearInterval(timer)
      dry.dispose()
      wet.dispose()
      this.stopReading = undefined
    }
  }

  private ramp(dry:number, wet:number) {
    const time = this.ctx.currentTime
    this.dry.gain.setTargetAtTime(dry,time,0.012)
    this.wet.gain.setTargetAtTime(wet,time,0.012)
  }

  select(side: 'dry' | 'wet') {
    if (!this.levels) return
    this.selected = side
    this.ramp(side === 'dry' ? this.levels.dry : 0, side === 'wet' ? this.levels.wet : 0)
  }

  end(preamp = this.preamp) {
    this.stopReading?.()
    this.levels = null
    if (this.selected || this.preamp !== preamp) this.ramp(0,preamp)
    this.selected = null
    this.preamp = preamp
  }
}
