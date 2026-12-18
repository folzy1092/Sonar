// Клавиатура выпадающего списка SonarSelect (docs/WINDOWS_CLIP_LYRICS_UI.md P1): что делает клавиша при
// закрытом и открытом списке. Чистая логика без DOM — компонент только применяет ответ.

export interface SelectKeyState {
  open: boolean
  /** Пункт под фокусом (−1 — нет). */
  active: number
  /** Выбранный сейчас пункт (−1 — нет). */
  selected: number
  /** Недоступные пункты, по порядку списка. */
  disabled: readonly boolean[]
}

export type SelectAction =
  | { type: 'open'; active: number }
  | { type: 'move'; active: number }
  | { type: 'choose'; index: number }
  /** `focus` — вернуть фокус на кнопку (Escape); Tab уводит фокус сам. */
  | { type: 'close'; focus: boolean }

/** Первый доступный пункт от `from` в сторону `dir` (включая `from`); −1 — таких нет. По кругу не идём. */
export function enabledFrom(disabled: readonly boolean[], from: number, dir: 1 | -1): number {
  for (let i = from; i >= 0 && i < disabled.length; i += dir) if (!disabled[i]) return i
  return -1
}

/** С какого пункта начинать при открытии: выбранный, если он доступен, иначе первый доступный. */
export function startIndex(disabled: readonly boolean[], selected: number): number {
  return selected >= 0 && selected < disabled.length && !disabled[selected] ? selected : enabledFrom(disabled, 0, 1)
}

/** Ответ на клавишу; `null` — клавиша не наша, пусть идёт дальше. */
export function selectKey(key: string, s: SelectKeyState): SelectAction | null {
  const { disabled } = s
  if (!s.open) {
    if (key === 'ArrowDown' || key === 'ArrowUp') {
      const at = startIndex(disabled, s.selected)
      return at < 0 ? null : { type: 'open', active: at }
    }
    return null
  }
  const last = disabled.length - 1
  const cur = s.active >= 0 ? s.active : startIndex(disabled, s.selected)
  // на краю списка остаёмся на месте, но клавишу всё равно забираем — иначе она прокрутит панель
  const move = (i: number): SelectAction => ({ type: 'move', active: i < 0 ? cur : i })
  switch (key) {
    case 'ArrowDown':
      return move(s.active < 0 ? cur : enabledFrom(disabled, cur + 1, 1))
    case 'ArrowUp':
      return move(s.active < 0 ? cur : enabledFrom(disabled, cur - 1, -1))
    case 'Home':
      return move(enabledFrom(disabled, 0, 1))
    case 'End':
      return move(enabledFrom(disabled, last, -1))
    case 'Enter':
    case ' ':
      return cur >= 0 && !disabled[cur] ? { type: 'choose', index: cur } : null
    case 'Escape':
      return { type: 'close', focus: true }
    case 'Tab':
      return { type: 'close', focus: false }
  }
  return null
}
