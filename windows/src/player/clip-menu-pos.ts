/** Положение меню видео над кнопкой: отступы от нижнего и правого краёв окна (не меньше 8 px).
 *  Считается заново при каждом изменении окна — кнопка в нижней панели переезжает вместе с ним. */
export function clipMenuPos(rect: { top: number; right: number }, viewport: { width: number; height: number }) {
  return {
    bottom: Math.max(8, viewport.height - rect.top + 8),
    right: Math.max(8, viewport.width - rect.right),
  }
}
