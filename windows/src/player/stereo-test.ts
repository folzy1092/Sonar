// Два канала, две секунды. Выход отдельный от музыкальных эффектов,
// чтобы пространственная обработка не подмешала сигнал в соседний канал.
export function stereoBuffer(ctx: BaseAudioContext) {
  const rate = ctx.sampleRate
  const size = Math.round(rate / 4)
  const buffer = ctx.createBuffer(2, 2 * rate, rate)
  for (let side = 0; side < 2; side++) {
    const channel = buffer.getChannelData(side)
    for (let k = 0; k < size; k++) {
      channel[side * rate + size + k] = .035 * Math.sin(Math.PI * k / size) ** 2 * Math.sin(2 * Math.PI * 440 * k / rate)
    }
  }
  return buffer
}

export function stereoSource(ctx: BaseAudioContext, level: number, destination: AudioNode = ctx.destination) {
  if (!Number.isFinite(level) || level <= 0 || level > 1) throw new RangeError('level')
  const gain = ctx.createGain()
  gain.gain.value = level
  const source = ctx.createBufferSource()
  source.buffer = stereoBuffer(ctx)
  source.connect(gain).connect(destination)
  return {
    source,
    dispose() {
      source.onended = null
      try { source.stop() } catch { /* запуск мог быть отменён */ }
      source.disconnect()
      gain.disconnect()
    },
  }
}
