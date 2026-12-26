// Только для сравнения на паузе. Выходы двух DeckChain уже включают изолятор,
// автоматизацию, поправку громкости и срезы. Громкость всего микса здесь не меняем.
// В каждом канале своя оценка фазы. Никакого сведения L и R в один сигнал.
export const LOW_MIX_WORKLET = `
class LowChannel {
  constructor() {
    this.pole = 1 - Math.exp(-2 * Math.PI * 155 / sampleRate)
    this.meter = 1 - Math.exp(-1 / (0.022 * sampleRate))
    this.ramp = 1 - Math.exp(-1 / (0.006 * sampleRate))
    this.a = this.b = this.aa = this.bb = this.ab = this.power = 0
    this.cutA = this.cutB = 0
    this.keepA = true
  }
  run(a, b, out) {
    for (let i=0; i<out.length; i++) {
      const x = a ? a[i] : 0, y = b ? b[i] : 0
      this.a += this.pole * (x - this.a)
      this.b += this.pole * (y - this.b)
      this.aa += this.meter * (this.a * this.a - this.aa)
      this.bb += this.meter * (this.b * this.b - this.bb)
      this.ab += this.meter * (this.a * this.b - this.ab)
      this.power += this.meter * (x*x + y*y - this.power)
      const total = this.aa + this.bb
      let ca = 0, cb = 0
      // Короткий щелчок, верх или одиночная дека не повод менять тембр.
      if (total > 1e-8 && total > this.power * 0.07 && Math.min(this.aa, this.bb) > total * 0.015) {
        const coherence = this.ab / Math.sqrt(this.aa * this.bb)
        const depth = Math.min(1, Math.max(0, (Math.abs(coherence) - 0.65) / 0.3))
        if (coherence > 0) {
          // Мощность сумма квадратов вместо квадрата суммы. Только в полосе низа.
          ca = cb = depth * (1 - Math.sqrt(total / (total + 2 * this.ab)))
        } else {
          // При встречном ходе отдаём низ более громкой деке. Небольшой
          // гистерезис не даёт перекидывать его каждый полупериод.
          if (this.aa > 1.1 * this.bb) this.keepA = true
          if (this.bb > 1.1 * this.aa) this.keepA = false
          if (this.keepA) cb = depth
          else ca = depth
        }
      }
      this.cutA += this.ramp * (ca - this.cutA)
      this.cutB += this.ramp * (cb - this.cutB)
      if (this.cutA < 1e-8) this.cutA = 0
      if (this.cutB < 1e-8) this.cutB = 0
      out[i] = x + y - this.cutA * this.a - this.cutB * this.b
    }
  }
}
class LowMix extends AudioWorkletProcessor {
  constructor() {
    super()
    this.left = new LowChannel()
    this.right = new LowChannel()
  }
  process(inputs, outputs) {
    const a = inputs[0], b = inputs[1], out = outputs[0]
    this.left.run(a[0], b[0], out[0])
    this.right.run(a[1] || a[0], b[1] || b[0], out[1])
    return true
  }
}
registerProcessor('sonar-low-mix', LowMix)
`

/** Контекст живёт одну пробу. Отказ загрузки не маскируем второй копией A. */
export async function lowMix(ctx: OfflineAudioContext) {
  const url = URL.createObjectURL(new Blob([LOW_MIX_WORKLET], { type: 'application/javascript' }))
  try {
    await ctx.audioWorklet.addModule(url)
  } finally {
    URL.revokeObjectURL(url)
  }
  return new AudioWorkletNode(ctx, 'sonar-low-mix', {
    numberOfInputs: 2, numberOfOutputs: 1, outputChannelCount: [2],
    channelCount: 2, channelCountMode: 'explicit',
  })
}
