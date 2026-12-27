// Короткое сообщение внизу окна («Добавлено в плейлист», ошибки). Показывает app/Toast.svelte.
// С `action` — кнопка в тосте («Отменить»): срабатывает один раз, только по клику, тост закрывается.
// Вторая кнопка (`second`) — для «Уже в твоих плейлистах»: «Открыть» и «Ещё копия».

export interface ToastAction {
  label: string
  run: () => unknown
}

class Toast {
  text = $state<string | null>(null)
  action = $state<ToastAction | null>(null)
  second = $state<ToastAction | null>(null)
  private timer: ReturnType<typeof setTimeout> | null = null

  private peer?: string

  dismissPeer(peer: string) {
    if (this.peer === peer) this.hide()
  }

  show(text: string, ms = 2600, action: ToastAction | null = null, second: ToastAction | null = null, peer?: string) {
    this.peer = peer
    this.text = text
    this.action = action
    this.second = action ? second : null
    if (this.timer) clearTimeout(this.timer)
    this.timer = setTimeout(() => this.hide(), ms)
  }

  hide() {
    if (this.timer) clearTimeout(this.timer)
    this.timer = null
    this.peer = undefined
    this.text = null
    this.action = null
    this.second = null
  }

  /** Кнопка тоста: закрыть и выполнить действие (один раз). */
  act(which: 'action' | 'second' = 'action') {
    const action = which === 'second' ? this.second : this.action
    this.hide()
    void action?.run()
  }
}

export const toast = new Toast()
