// Где в файле лежит секунда t: точки «время → байт» из разобранных кадров, SEEKTABLE FLAC
// или оглавления Xing MP3. Близкая точка — прыжок прямо на неё, далёкая — середина отрезка
// между соседними точками (для CBR это ровно битрейт).

export interface SeekMark {
  time: number
  offset: number
}

export interface SeekTarget extends SeekMark {
  /** true — точка из индекса, время в ней точное; false — оценка по отрезку */
  known: boolean
}

/** точки чаще раза в секунду не держим */
const MIN_GAP_SEC = 1
/** ближе этого к цели — прыгаем на саму точку и доигрываем до цели */
const NEAR_SEC = 10

export class SeekIndex {
  private marks: SeekMark[] = []

  /**
   * `start` — первый кадр (время 0), `end` — конец файла и длительность, если известны.
   */
  constructor(
    private readonly start: SeekMark,
    private end: SeekMark | null = null,
  ) {}

  setEnd(end: SeekMark | null) {
    this.end = end
  }

  get size() {
    return this.marks.length
  }

  add(time: number, offset: number) {
    if (!(time >= 0) || !(offset >= this.start.offset)) return
    const i = this.upper(time)
    const prev = this.marks[i - 1]
    const next = this.marks[i]
    if (prev && time - prev.time < MIN_GAP_SEC) return
    if (next && next.time - time < MIN_GAP_SEC) return
    this.marks = [...this.marks.slice(0, i), { time, offset }, ...this.marks.slice(i)]
  }

  locate(t: number): SeekTarget {
    const target = Math.max(0, t)
    const i = this.upper(target)
    const lo = this.marks[i - 1] ?? this.start
    if (target - lo.time <= NEAR_SEC) return { ...lo, known: true }
    const hi = this.marks[i] ?? this.end
    if (!hi || hi.time <= lo.time || hi.offset <= lo.offset) return { ...lo, known: true }
    const share = Math.min(1, (target - lo.time) / (hi.time - lo.time))
    return { time: target, offset: Math.floor(lo.offset + share * (hi.offset - lo.offset)), known: false }
  }

  /** первый индекс с временем > t */
  private upper(t: number): number {
    let a = 0
    let b = this.marks.length
    while (a < b) {
      const m = (a + b) >> 1
      if (this.marks[m].time <= t) a = m + 1
      else b = m
    }
    return a
  }
}
