// Выбор строк для карточки строк (docs/PACK_2.md §5): меню текста → «Карточка со строками» включает режим,
// клик по строке её отмечает (не перематывает), до LYRIC_MAX_LINES штук; правый клик по строке — с неё и начинаем.
import { LYRIC_MAX_LINES } from '../lib/lyric-card-layout'

class LyricPick {
  on = $state(false)
  /** Номера выбранных строк, по порядку в тексте. */
  picked = $state<number[]>([])
  /** Строка под правым кликом — меню текста начнёт выбор с неё. */
  hint: number | null = null

  start(first: number | null = this.hint) {
    this.picked = first === null ? [] : [first]
    this.hint = null
    this.on = true
  }

  toggle(i: number) {
    if (this.picked.includes(i)) this.picked = this.picked.filter((x) => x !== i)
    else if (this.picked.length < LYRIC_MAX_LINES) this.picked = [...this.picked, i].sort((a, b) => a - b)
  }

  cancel() {
    this.on = false
    this.picked = []
    this.hint = null
  }
}

export const lyricPick = new LyricPick()
