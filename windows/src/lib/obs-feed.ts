// Плашка OBS (PACK_2 §6): что интерфейс отдаёт в Rust (`obs_feed`) — строки синхронного текста текущего трека
// со сдвигом и цвет акцента обложки. Строку под позицией выбирает уже Rust (`obs.rs` `lyric_at`).
import type { Line } from '../lyrics/core/types'

export interface ObsFeed {
  track_ref: string
  /** `[начало в мс по времени трека, текст]`, по возрастанию. */
  lines: [number, string][]
  accent: string | null
}

export interface ObsFeedInput {
  /** Переключатель `obs.lyrics`. */
  enabled: boolean
  /** Текущий трек плеера. */
  currentRef: string | null
  /** Для какого трека загружен текст (`lyrics.ref`). */
  lyricsRef: string | null
  synced: boolean
  lines: readonly Line[]
  /** Сдвиг текста, секунды: строка видна, когда `время + сдвиг ≥ line.time` (как LyricsView). */
  offsetSec: number
  accent: readonly [number, number, number] | null
}

const hex = (n: number) => Math.max(0, Math.min(255, Math.round(n))).toString(16).padStart(2, '0')

export function rgbToHex(rgb: readonly [number, number, number] | null): string | null {
  if (!rgb || rgb.some((n) => !Number.isFinite(n))) return null
  return `#${rgb.map(hex).join('')}`
}

export function obsFeed(input: ObsFeedInput): ObsFeed {
  const ref = input.currentRef ?? ''
  const usable = input.enabled && input.synced && !!ref && input.lyricsRef === ref
  const lines: [number, string][] = usable
    ? input.lines
        .filter((l) => !l.isBackground && Number.isFinite(l.time))
        .map((l): [number, string] => [Math.max(0, Math.round((l.time - input.offsetSec) * 1000)), l.text.trim()])
        .sort((a, b) => a[0] - b[0])
    : []
  return { track_ref: ref, lines, accent: rgbToHex(input.accent) }
}

/** Ключ для сравнения: одно и то же в Rust повторно не шлём. */
export function obsFeedKey(f: ObsFeed): string {
  return JSON.stringify(f)
}

/** Размер источника «Браузер» в OBS под стиль плашки (поля 8 px вокруг, см. obs.html). */
export function obsSourceSize(style: 'card' | 'island' | 'strip', lyrics: boolean): { w: number; h: number } {
  if (style === 'island') return { w: 360, h: 72 }
  if (style === 'strip') return { w: 720, h: 52 }
  return { w: 450, h: lyrics ? 156 : 130 }
}
