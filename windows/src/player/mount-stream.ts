import Hls from 'hls.js'
import type { StreamUrl } from '../lib/api'
import { mountFile, releaseMse } from './mse/mse-stream'
import { setDeckOutput } from './output-volume'

/** Один путь подготовки источника для основного плеера и второго дека при сведении. */
export async function mountStream(el: HTMLAudioElement, s: StreamUrl, atSec: number, useMse: boolean): Promise<Hls | null> {
  if (s.kind !== 'hls') {
    await mountFile(el, s.url, s.quality, atSec, useMse)
    return null
  }

  releaseMse(el)
  setDeckOutput(el, 'stream')
  if (!Hls.isSupported()) {
    el.src = s.url
    if (atSec) el.currentTime = atSec
    return null
  }
  // Храним полминуты позади позиции, чтобы перематывать рядом без нового запроса.
  const hls = new Hls({ startPosition: atSec, backBufferLength: 30 })
  hls.loadSource(s.url)
  hls.attachMedia(el)
  return hls
}
