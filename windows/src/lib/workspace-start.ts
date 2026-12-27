/** Заставка перестаёт перехватывать ввод с началом своего исчезновения.
 * Два кадра дают рабочему окну отрисоваться. Автозапуск в трей ждёт первого показа.
 * Чтение владельца, доступ к сборке и восстановление плеера не зависят от этого ожидания. */
export function afterWorkspacePaint(run:()=>void) {
  let frame = 0
  let stopped = false
  let ready = false
  function stop() {
    stopped = true
    cancelAnimationFrame(frame)
    document.removeEventListener('visibilitychange', resume)
  }
  function resume() {
    cancelAnimationFrame(frame)
    ready = false
    if (!stopped && !document.hidden) frame = requestAnimationFrame(check)
  }
  function check() {
    if (stopped || document.hidden) return
    const splash = document.getElementById('splash')
    if (!document.querySelector('.stage') || (splash && !splash.classList.contains('out'))) ready = false
    else if (ready) {
      stop()
      run()
      return
    } else ready = true
    frame = requestAnimationFrame(check)
  }
  document.addEventListener('visibilitychange',resume)
  resume()
  return stop
}
