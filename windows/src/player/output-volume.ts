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

// Звонок меняет усиление уже сведённого сигнала отдельно от ползунка и таймера сна.
// В скрытом WKWebView таймеры JS могут проснуться только через секунду.
export function setCallGain(node: GainNode, quiet: boolean) {
  const { gain, context } = node
  const now = context.currentTime
  const level = quiet ? 0.2 : 1
  const from = gain.value
  gain.cancelScheduledValues(now)
  if (context.state !== 'running' || Math.abs(level - from) < 1e-6) {
    gain.setValueAtTime(level, now)
    return
  }
  gain.setValueAtTime(from, now)
  // Та же кривая, что у ползунка на деке. Новый звонок может прервать возврат уровня.
  for (let i = 1; i <= 8; i++) {
    const k = 1 - (1 - i / 8) ** 3
    gain.linearRampToValueAtTime(i === 8 ? level : from + (level - from) * k, now + i / 10)
  }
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
