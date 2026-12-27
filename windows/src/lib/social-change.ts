/** Один сигнал для ответа на своё действие и изменений с другого устройства. */
type Listener = (peer: string, local: boolean) => void
const listeners = new Set<Listener>()

export function onSocialChange(listener: Listener) {
  listeners.add(listener)
  return () => { listeners.delete(listener) }
}

export function socialChanged(peer: string, local = false) {
  if (!peer) return
  for (const listener of listeners) listener(peer, local)
}
