// Тот же расчёт слов и прозрачности соседних строк, что в LyricsView.svelte.
import { synthWords } from '../../../windows/src/lyrics/core/motion'

export const lineSeconds = 3.8

export function demoLines(texts: string[]) {
  return texts.map((text, i) => synthWords({
    text, time: i * lineSeconds, duration: lineSeconds - .35, isBackground: false,
  }))
}

export function lyricFrame(lines: ReturnType<typeof demoLines>, elapsed: number) {
  const total = lineSeconds * lines.length
  const position = elapsed % total
  const index = Math.floor(position / lineSeconds)
  const fills = lines[index].map(w => Math.max(0, Math.min(1, (position - w.time) / w.duration)))
  return { index, position, total, fills }
}
