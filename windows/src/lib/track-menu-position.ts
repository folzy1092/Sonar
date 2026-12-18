export interface PointEdges { left: number; right: number; top: number; bottom: number }
export interface Viewport { left: number; top: number; width: number; height: number }
export interface MenuEdges { above: boolean; alignRight: boolean }
const clamp = (n: number, min: number, max: number) => Math.min(Math.max(n,min), Math.max(min,max))

export function menuPosition(box: Viewport, anchor: PointEdges, height: number, previous?: MenuEdges) {
  const x = box.left + 8, y = box.top + 8, right = box.left + box.width - 8, bottom = box.top + box.height - 8
  const width = Math.max(0, Math.min(268, box.width - 16))
  const upper = clamp(anchor.top, y, bottom), lower = clamp(anchor.bottom, y, bottom)
  const up = upper - y, down = bottom - lower
  // Once open, keep the same edge unless even the header, back and a row no longer fit.
  const minimum = Math.min(height, 136)
  const above = previous ? previous.above ? !(up < minimum && down > up) : down < minimum && up > down : down < height && up > down
  const fitsLeft = anchor.right - width >= x, fitsRight = anchor.left + width <= right
  const alignRight = previous ? previous.alignRight ? fitsLeft || !fitsRight : !fitsRight && fitsLeft : !fitsRight
  const maxHeight = Math.max(0, above ? up : down)
  return { left: clamp(alignRight ? anchor.right - width : anchor.left, x, right-width),
    top: above ? upper - Math.min(height,maxHeight) : lower, width, maxHeight, above, alignRight }
}
