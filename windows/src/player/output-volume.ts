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

// В WKWebView обычный файл проходит через Web Audio, а HLS и MediaSource
// звучат прямо из <audio>. Один и тот же дек за время жизни меняет оба пути.
const outputs = new WeakMap<HTMLMediaElement, { direct: boolean; level: number }>()

export function setDeckOutput(deck: HTMLMediaElement, route: 'stream' | 'file') {
  const output = outputs.get(deck)
  if (!output) return // Без отдельного мастера ползунок всегда управляет самим элементом.
  output.direct = route === 'stream'
  // Установить до play(), даже если после смены трека ползунок не двигали.
  deck.volume = output.direct ? output.level : 1
}

export function applyOutputVolume(master: GainNode | null, decks: HTMLAudioElement[], level: number, streamDuck = 1) {
  const target = Number.isFinite(level) ? Math.min(1, Math.max(0, level)) : 0
  if (!master) {
    for (const deck of decks) {
      outputs.delete(deck)
      deck.volume = target
    }
    return
  }
  for (const deck of decks) {
    let output = outputs.get(deck)
    if (!output) {
      output = { direct: false, level: 0 }
      outputs.set(deck, output)
    }
    output.level = target * streamDuck
    if (output.direct) deck.volume = output.level
  }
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
