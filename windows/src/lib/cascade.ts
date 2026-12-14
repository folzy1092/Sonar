// Каскад появления (класс .cascade в app.css) — один раз при показе и заново, когда меняется ключ
// (новые результаты поиска). Потом класс снимается, чтобы перестановка строк не «мигала».
// По умолчанию анимируются первые восемь детей (длинные списки не оживляем целиком).
function attach(node: HTMLElement, key: unknown, all: boolean) {
  let timer: ReturnType<typeof setTimeout> | undefined
  const run = () => {
    if (all) {
      // номер ребёнка для задержки (потолок задержки — в CSS `.cascade.all`)
      const kids = node.children
      for (let i = 0; i < kids.length; i++) (kids[i] as HTMLElement).style.setProperty('--i', String(i))
    }
    node.classList.add('cascade')
    clearTimeout(timer)
    timer = setTimeout(() => node.classList.remove('cascade'), 1000)
  }
  if (all) node.classList.add('all')
  run()
  return {
    update(next?: unknown) {
      if (next === key) return
      key = next
      node.classList.remove('cascade')
      void node.offsetWidth
      run()
    },
    destroy() {
      clearTimeout(timer)
    },
  }
}

export function cascade(node: HTMLElement, key?: unknown) {
  return attach(node, key, false)
}

/** Каскад для коротких наборов (чипы, плитки, результаты поиска — до пары десятков штук): анимируются
 *  ВСЕ дети, задержка растёт с номером, но упирается в потолок (см. `.cascade.all` в app.css). */
export function cascadeAll(node: HTMLElement, key?: unknown) {
  return attach(node, key, true)
}
