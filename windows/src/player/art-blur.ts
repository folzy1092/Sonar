/** Тройной box-blur RGBA, края отражаются точно как в исходном art-field.
 * Индексы отражения зависят только от размера и радиуса: готовим их один раз,
 * а не выполняем деление с остатком для каждого канала и пикселя во всех шести проходах. */
export function blurArtwork(data: Uint8ClampedArray, w: number, h: number, radius: number) {
  let src = Float32Array.from(data)
  let dst = new Float32Array(data.length)
  const r = Math.max(1, Math.round(radius))
  const divisor = 2 * r + 1
  const offsets = (len: number, stride: number) => {
    const table = new Uint32Array(len + 2 * r + 1)
    for (let j = 0; j < table.length; j++) {
      const i = j - r
      const m = ((i % (2 * len)) + 2 * len) % (2 * len)
      table[j] = (m < len ? m : 2 * len - m - 1) * stride
    }
    return table
  }
  const axes = [
    { len: w, lines: h, pixel: 4, line: w * 4, reflected: offsets(w, 4) },
    { len: h, lines: w, pixel: w * 4, line: 4, reflected: offsets(h, w * 4) },
  ]
  for (let pass = 0; pass < 3; pass++) {
    for (const axis of axes) {
      const { len, lines, pixel, line, reflected } = axis
      for (let j = 0; j < lines; j++) {
        const base = j * line
        for (let c = 0; c < 4; c++) {
          const start = base + c
          let sum = 0
          // Keep the original accumulation order and float32 scratch buffers to preserve every pixel.
          for (let k = 0; k < divisor; k++) sum += src[start + reflected[k]]
          for (let i = 0, pos = start; i < len; i++, pos += pixel) {
            dst[pos] = sum / divisor
            sum += src[start + reflected[i + divisor]] - src[start + reflected[i]]
          }
        }
      }
      ;[src, dst] = [dst, src]
    }
  }
  data.set(src)
}

/** The old median was used only for one threshold comparison, not as a value.
 * Count samples below that threshold: the sorted upper median is bright exactly
 * when at most floor(n/2) samples are below it. No sample array or sorting. */
export function artworkExposure(data: Uint8ClampedArray): number {
  let darker = 0
  let max = 0
  for (let i = 0; i < data.length; i += 4) {
    if ((0.2126 * data[i] + 0.7152 * data[i + 1] + 0.0722 * data[i + 2]) / 255 < 0.58) darker++
    max = Math.max(max, data[i], data[i + 1], data[i + 2])
  }
  return !data.length || darker <= Math.floor(data.length / 8) ? 1 : Math.min(1.43, 0.221 / Math.max(0.12, max / 255))
}
