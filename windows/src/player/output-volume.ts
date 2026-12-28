// В WebKit громкость <audio> может не влиять на сигнал MediaElementAudioSourceNode.
// Выходной регулятор ставим после нормализации, эффектов и сведения обеих дек.
export function connectVolume(source: AudioNode, destination: AudioNode, platform: string): GainNode | null {
  if (!platform.startsWith('Mac')) {
    source.connect(destination)
    return null
  }
  const master = source.context.createGain()
  master.gain.value = 0
  source.connect(master)
  master.connect(destination)
  return master
}

export function applyOutputVolume(master: GainNode | null, decks: HTMLAudioElement[], level: number) {
  const target = Number.isFinite(level) ? Math.min(1, Math.max(0, level)) : 0
  if (!master) {
    for (const deck of decks) deck.volume = target
    return
  }
  // Деки остаются на единичном уровне. Иначе там, где WebKit учитывает
  // громкость элемента, одно и то же приглушение применилось бы дважды.
  const { gain, context } = master
  const now = context.currentTime
  const current = gain.value
  gain.cancelScheduledValues(now)
  if (context.state !== 'running') {
    gain.setValueAtTime(target, now)
    return
  }
  gain.setValueAtTime(current, now)
  gain.linearRampToValueAtTime(target, now + 0.008)
}
