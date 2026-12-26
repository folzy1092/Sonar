/** The same discrete percentages that the settings-profile codec already accepts. */
export const SCALE_STEPS = [75, 90, 100, 110, 125] as const
export function scaleShortcut(e: Pick<KeyboardEvent, 'key' | 'ctrlKey' | 'altKey' | 'metaKey' | 'isComposing' | 'defaultPrevented'>, current: number): number | undefined {
  if (!e.ctrlKey || e.altKey || e.metaKey || e.isComposing || e.defaultPrevented) return
  if (e.key === '0') return 100
  if (e.key === '+' || e.key === '=') return SCALE_STEPS.find((v) => v > current) ?? 125
  if (e.key === '-' || e.key === '−') return [...SCALE_STEPS].reverse().find((v) => v < current) ?? 75
}
