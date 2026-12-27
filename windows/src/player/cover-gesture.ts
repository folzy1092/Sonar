type Point = Pick<PointerEvent,'pointerId' | 'clientX' | 'clientY'>
export type CoverAction = 'next' | 'previous' | 'back' | 'queue'

/** Один палец на обложке. Выбор оси необратим до отпускания, диагональ и смена направления отменяют жест. */
export class CoverGesture {
  private start: Point | null = null
  private axis: CoverAction | null = null
  private threshold = 0

  begin(e: Point & Pick<PointerEvent,'isPrimary' | 'pointerType'>, width: number) {
    this.cancel()
    if (e.pointerType !== 'touch' || !e.isPrimary) return
    this.start = e
    this.threshold = Math.min(80, Math.max(48, width * 0.16))
  }

  cancel() {
    this.start = this.axis = null
  }

  move(e: Point) {
    if (!this.start || e.pointerId !== this.start.pointerId) return
    const x = e.clientX - this.start.clientX
    const y = e.clientY - this.start.clientY
    const a = Math.abs(x), b = Math.abs(y)
    const distance = Math.max(a, b)
    if (distance < 24) return
    const axis = a > b ? (x < 0 ? 'next' : 'previous') : (y < 0 ? 'queue' : 'back')
    if (Math.min(a, b) * 1.6 > distance || this.axis && this.axis !== axis) {
      this.cancel()
      return
    }
    this.axis = axis
    return distance
  }

  end(e: Point) {
    const distance = this.move(e)
    const action = distance && distance >= this.threshold ? this.axis : null
    this.cancel()
    return action
  }
}
