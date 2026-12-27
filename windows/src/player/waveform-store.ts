import { api, onLocalFilesChanged } from '../lib/api'
import { onLibraryScopeChange } from '../lib/library-scope'
import { withAudioFile } from './blend/file-use.svelte'
import { audioPeaks, WaveformCache } from './waveform'

const cache = new WaveformCache(async (ref, signal) => {
  if (!ref.startsWith('local:')) throw new Error('Нет локальной записи')
  const { decodeLocal } = await import('./blend/analyze.svelte')
  signal.throwIfAborted()
  return withAudioFile(ref, async () => {
    const src = await api.blendSource(ref)
    const pcm = await decodeLocal(ref, src, signal, 44100)
    return audioPeaks(pcm, signal)
  })
})

onLibraryScopeChange(() => cache.clear())
const listeners = new Set<() => void>()
onLocalFilesChanged(() => {
  cache.clear()
  for (const refresh of listeners) refresh()
})

export function watchLocalPeaks(ref: string, receive: (peaks: Float32Array | null) => void) {
  let stop = cache.watch(ref, receive)
  function refresh() {
    stop()
    receive(null)
    stop = cache.watch(ref, receive)
  }
  listeners.add(refresh)
  return () => {
    listeners.delete(refresh)
    stop()
  }
}
