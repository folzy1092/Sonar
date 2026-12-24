/** Player material is independent of window Mica, theme, style and mini-player layout. */
export type PlayerSurfaceMaterial = 'matte' | 'glass'
export const DEFAULT_SURFACE_OPACITY = 35

export function surfaceMaterial(raw: unknown): PlayerSurfaceMaterial {
  return raw === 'glass' ? 'glass' : 'matte'
}

/** Persisted values might originate in an older/malformed settings store. */
export function surfaceOpacity(raw: unknown): number {
  return typeof raw === 'number' && Number.isFinite(raw)
    ? Math.max(5, Math.min(100, Math.round(raw / 5) * 5)) : DEFAULT_SURFACE_OPACITY
}
