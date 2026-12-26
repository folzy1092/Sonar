// Режим только в памяти этого окна. В файл настроек и переносимый профиль не попадает.
import { onLibraryScopeChange } from './library-scope'

class PrivateSession {
  #active = $state(false)
  #generation = 0

  constructor() {
    onLibraryScopeChange(changed => {
      if (changed) {
        this.#generation++
        this.#active = false
      }
    })
  }

  get active() { return this.#active }
  set(active: boolean) {
    if (active === this.#active) return
    this.#generation++
    this.#active = active
  }

  // Скрываем всё прослушивание при пересечении границы в любом направлении.
  // Запоздалый ответ пульта также не может пережить включение и отключение режима.
  mark() { return this.#active ? null : this.#generation }
  publicSince(start: number | null) {
    return !this.#active && start !== null && start === this.#generation
  }
}
export const privateSession = new PrivateSession()
