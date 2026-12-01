// Показ перезаливов (docs/TITLE_SPLIT.md «Показ», настройка `lyrics.reupload_display`): у играющего трека, который
// залил не автор, плеер показывает настоящего артиста и чистое название, а залившего — мелко «залил …».
// Пару считает Rust (`lyrics/display.rs`: ручная пара из админки «Тексты» с `display` или разбор `search_pair`);
// ref, лайки и история не меняются — только показ. Пара iPhone — `Core/Lyrics/ReuploadDisplay.swift`.
import { untrack } from 'svelte'
import { api, type Track } from './api'
import { isTauri } from './tauri'
import { settings } from './settings.svelte'
import { player } from '../player/player.svelte'

export interface ReuploadShown {
  ref: string
  title: string
  artist: string
  /** Кто залил — исходный «артист» трека. */
  uploader: string
}

/** Перезаливы бывают только там, где заливает кто угодно — зеркало `may_be_reupload` в `display.rs`. */
export function mayBeReupload(ref: string): boolean {
  return ref.startsWith('sc:') || ref.startsWith('yt:')
}

class Reupload {
  shown = $state<ReuploadShown | null>(null)
  #seq = 0
  #started = false

  /** Следить за играющим треком и настройкой; один раз при запуске. */
  start() {
    if (!isTauri || this.#started) return
    this.#started = true
    $effect.root(() => {
      $effect(() => {
        const track = player.current
        const on = settings.get('lyrics.reupload_display')
        untrack(() => void this.#load(track, on))
      })
    })
  }

  /** Что показать у этого трека; `null` — как есть. */
  of(track: Track | null | undefined): ReuploadShown | null {
    return track && this.shown?.ref === track.ref ? this.shown : null
  }

  async #load(track: Track | null, on: boolean) {
    const seq = ++this.#seq
    if (!track || !on || !mayBeReupload(track.ref)) {
      this.shown = null
      return
    }
    try {
      const v = await api.reuploadView(track.ref, track.artist, track.title)
      if (seq !== this.#seq) return
      this.shown = v ? { ref: track.ref, title: v.title, artist: v.artist, uploader: track.artist } : null
    } catch (e) {
      if (seq === this.#seq) this.shown = null
      console.warn('перезалив: пара не посчиталась', e)
    }
  }
}

export const reupload = new Reupload()
