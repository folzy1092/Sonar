// Настройки сведения (docs/BLEND.md §7.3, §10.2): `audio.blend_type` → `BlendSettings` контроллера и выбор
// «Переход между треками» (Обычный · Кроссфейд · Сведение) поверх `audio.blend` и `audio.crossfade`.

import type { BlendSettings } from './controller.svelte'
import { BLEND_KINDS, type BlendType } from './planner'

export const BLEND_TYPES: readonly BlendType[] = ['auto', ...BLEND_KINDS]
/** Кроссфейд, который включается выбором «Кроссфейд», если длины ещё нет, с. */
export const CROSSFADE_DEFAULT_SEC = 6

export function blendType(value: unknown): BlendType {
  return BLEND_TYPES.includes(value as BlendType) ? value as BlendType : 'auto'
}

export type TransitionMode = 'normal' | 'crossfade' | 'blend'

/** Автоматический план использует один и тот же профиль на всех переходах. */
export function blendSettings(type: unknown): BlendSettings {
  return { type: blendType(type), timing: { mode: 'auto' }, lengthSec: 10, cutSec: 16, tempoTolPct: 8, keyShift: true }
}

export function transitionMode(blend: boolean, crossfadeSec: number): TransitionMode {
  if (blend) return 'blend'
  return crossfadeSec > 0 ? 'crossfade' : 'normal'
}

/** Что записать в `audio.blend` и `audio.crossfade`. Сведение длину кроссфейда не трогает — это подстраховка. */
export function applyMode(mode: TransitionMode, crossfadeSec: number): { blend: boolean; crossfade: number } {
  if (mode === 'blend') return { blend: true, crossfade: crossfadeSec }
  if (mode === 'crossfade') return { blend: false, crossfade: crossfadeSec > 0 ? crossfadeSec : CROSSFADE_DEFAULT_SEC }
  return { blend: false, crossfade: 0 }
}
