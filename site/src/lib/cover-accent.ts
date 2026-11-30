// Акцент профиля из обложки (SITE_PROFILE §2 п. 1): та же идея, что тема под обложку в приложении
// (`windows/src/theme/palette.ts` `kmeans` + `pickAccent`), но короче — только акцент, на тёмном фоне сайта.
// Серая / чёрно-белая обложка → null: профиль остаётся в цветах сайта.

export type RGB = [number, number, number]

export function rgbToHsl([r, g, b]: RGB): [number, number, number] {
  r /= 255
  g /= 255
  b /= 255
  const max = Math.max(r, g, b)
  const min = Math.min(r, g, b)
  const l = (max + min) / 2
  if (max === min) return [0, 0, l]
  const d = max - min
  const s = l > 0.5 ? d / (2 - max - min) : d / (max + min)
  let h: number
  if (max === r) h = (g - b) / d + (g < b ? 6 : 0)
  else if (max === g) h = (b - r) / d + 2
  else h = (r - g) / d + 4
  return [h / 6, s, l]
}

/** k-means (k = 5) по пикселям RGBA, центры — по равным шагам (детерминирован, как на ПК). */
export function kmeans(px: ArrayLike<number>, k = 5, iters = 8): { color: RGB; share: number }[] {
  const pts: RGB[] = []
  for (let i = 0; i + 3 < px.length; i += 4) if (px[i + 3] > 128) pts.push([px[i], px[i + 1], px[i + 2]])
  if (!pts.length) return []
  const step = Math.max(1, Math.floor(pts.length / k))
  let centers: RGB[] = Array.from(
    { length: Math.min(k, pts.length) },
    (_, i) => [...pts[Math.min(pts.length - 1, i * step)]] as RGB,
  )
  const assign = new Array<number>(pts.length).fill(0)
  for (let it = 0; it < iters; it++) {
    pts.forEach((p, i) => {
      let bd = Infinity
      centers.forEach((c, j) => {
        const d = (p[0] - c[0]) ** 2 + (p[1] - c[1]) ** 2 + (p[2] - c[2]) ** 2
        if (d < bd) {
          bd = d
          assign[i] = j
        }
      })
    })
    centers = centers.map((c, j) => {
      let n = 0
      const sum = [0, 0, 0]
      pts.forEach((p, i) => {
        if (assign[i] !== j) return
        n++
        sum[0] += p[0]
        sum[1] += p[1]
        sum[2] += p[2]
      })
      return n ? (sum.map((v) => Math.round(v / n)) as RGB) : c
    })
  }
  const counts = centers.map((_, j) => assign.filter((a) => a === j).length)
  return centers.map((color, j) => ({ color, share: counts[j] / pts.length })).filter((c) => c.share > 0)
}

/** Самый «цветной» кластер: насыщенность × √доля; почти чёрные, белые и серые не берём (правила ПК `pickAccent`). */
export function pickAccent(px: ArrayLike<number>): RGB | null {
  let best: RGB | null = null
  let bestScore = 0
  for (const { color, share } of kmeans(px)) {
    const [, s, l] = rgbToHsl(color)
    if (l < 0.1 || l > 0.92 || s < 0.15) continue
    const score = s * Math.sqrt(share)
    if (score > bestScore) {
      bestScore = score
      best = color
    }
  }
  return best
}

/** Акцент для текста и полосок на тёмном фоне сайта: тот же оттенок, светлота 62–80 %, насыщенность ≤ 85 %. */
export function accentCss(c: RGB): string {
  const [h, s, l] = rgbToHsl(c)
  const light = Math.min(0.8, Math.max(0.62, l))
  return `hsl(${Math.round(h * 360)} ${Math.round(Math.min(0.85, s) * 100)}% ${Math.round(light * 100)}%)`
}
