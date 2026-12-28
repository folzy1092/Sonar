import sharp from 'sharp'
import { coverPalette, themeFrom } from '../../../windows/src/theme/palette'
import { coverUrl } from './demo-songs'

// Палитры строятся один раз в Astro. В браузер попадают только цвета.
const cache = new Map<number, Promise<ReturnType<typeof coverPalette>>>()
function palette(cv: number) {
  const pixels = cache.get(cv) ?? sharp('public' + coverUrl(cv)).resize(48, 48)
    .ensureAlpha().raw().toBuffer().then(data => coverPalette(new Uint8ClampedArray(data)))
  cache.set(cv, pixels)
  return pixels
}

export async function demoTheme(cv: number, light = false) {
  const info = await palette(cv)
  const colors = themeFrom(info?.automaticNeutral ? null : info?.accent ?? null, 'classic', light,
    info ? { lightness: info.lightness, strength: 'medium', confirmedColor: !info.automaticNeutral } : null,
    { tint: 'duo', tone: info?.base ?? null })
  return Object.fromEntries(['--bg','--text','--text-2','--surface-1','--surface-2','--accent'].map(k => [k, colors.vars[k]]))
}
