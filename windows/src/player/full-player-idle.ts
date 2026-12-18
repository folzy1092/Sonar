export const FULL_IDLE_MS = 2500

/** Only user input or a change in interaction state starts a new countdown. */
export function fullscreenIdle(hide: (hidden: boolean) => void) {
  let allowed = false
  let timer: ReturnType<typeof setTimeout> | undefined
  function input() {
    clearTimeout(timer)
    hide(false)
    if (allowed) timer = setTimeout(() => { if (allowed) hide(true) }, FULL_IDLE_MS)
  }
  return {
    input,
    allow(value: boolean) {
      if (allowed === value) return
      allowed = value
      input()
    },
    stop() {
      allowed = false
      clearTimeout(timer)
    },
  }
}
