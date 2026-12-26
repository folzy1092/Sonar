// Обе пробы занимают ровно пять секунд. В середине меняется только ширина наложения.
export const duration = 5
export type Width = 1 | 4
export function levels(second: number, width: Width) {
  const phase = Math.max(0, Math.min(1,(second - (duration - width) / 2) / width))
  const edge = Math.max(0, Math.min(1, second / .04, (duration - second) / .04))
  return [edge * Math.cos(phase * Math.PI / 2), edge * Math.sin(phase * Math.PI / 2)] as const
}

export function paths(width: Width) {
  return [0, 1].map(channel => Array.from({length:251}, (_,i) => {
    const y = 52 - 46 * levels(i * duration / 250, width)[channel]
    return (i ? 'L' : 'M') + i + ',' + y.toFixed(2)
  }).join(''))
}

/** Два негромких тестовых тона. На краях короткие рампы против щелчка. */
export function signal(samples: Float32Array, rate: number, width: Width) {
  for (let i = 0; i < samples.length; i++) {
    const at = i / rate
    const [a,b] = levels(at,width)
    samples[i] = .08 * (a * Math.sin(2 * Math.PI * 319 * at) + b * Math.sin(2 * Math.PI * 637 * at))
  }
}
