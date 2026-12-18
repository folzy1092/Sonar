// Режим «Клипы» в окне: автомат `controller.ts` с настоящими зависимостями — сервер Sonar (`clip_search`, только
// название, исполнители и длительность), офлайн-режим, плеер, локальный видеофон и память выбора на этом устройстве.
// Флаг режима — только на эту сессию окна: в настройки не пишется и при новом запуске не включается сам.
import { untrack } from 'svelte'
import { api, type Track } from '../api'
import { offline } from '../offline.svelte'
import { player } from '../../player/player.svelte'
import { deviceVideo } from '../local-video/device.svelte'
import { ClipController, type ClipTrack, type ClipView } from './controller'
import { readClipMemory, type ClipMemory } from './memory'

const MEMORY_KEY = 'sonar.clip.watch-links.v1'

export function loadClipMemory(): ClipMemory {
  try { return readClipMemory(JSON.parse(localStorage.getItem(MEMORY_KEY) ?? 'null')) } catch { return readClipMemory(null) }
}

class ClipSession {
  view = $state.raw<ClipView>({ kind: 'off' })
  /** Растёт на каждую запись памяти — ручная ссылка перечитывает сохранённый выбор. */
  memoryRevision = $state(0)
  readonly ctl = new ClipController({
    offline: () => offline.on,
    search: ({ title, artists, durationMs }) => api.clipSearch(title, artists, durationMs),
    // свой видеофон — только если он включён на этом устройстве: иначе показывать нечего, ищем клип
    hasLocal: async (ref) => {
      if (!deviceVideo.enabled) return false
      await deviceVideo.load(ref)
      return !!deviceVideo.entry(ref).file
    },
    readMemory: () => loadClipMemory(),
    writeMemory: (memory) => this.saveMemory(memory),
    playing: () => player.playing,
    currentRef: () => player.current?.ref ?? null,
    pause: () => player.pause(),
    resume: () => { void player.play(false) },
    next: () => { void player.next(false) },
    transitioning: () => player.transitioning,
    blending: () => player.blendOn,
    later: (fn, ms) => { const t = setTimeout(fn, ms); return () => clearTimeout(t) },
  })

  constructor() {
    this.ctl.subscribe(v => { this.view = v })
  }

  saveMemory(memory: ClipMemory) {
    try { localStorage.setItem(MEMORY_KEY, JSON.stringify(memory)) } catch { /* выбор живёт до конца сессии */ }
    this.memoryRevision++
  }

  get enabled() { return this.view.kind !== 'off' }
  /** На месте обложки — экран клипа (видео, поиск, выбор, причина). Локальный файл и пропуск — обычный плеер. */
  get staged() { return !['off', 'idle', 'local', 'skipped'].includes(this.view.kind) }
  get local() { return this.view.kind === 'local' }
}

export const clips = new ClipSession()

/** Запись для сопоставления: перезалив — под настоящим артистом, не под загрузившим. */
export function clipTrack(track: Track | null, shown: { title: string; artist: string } | null): ClipTrack | null {
  if (!track) return null
  return { ref: track.ref, title: shown?.title ?? track.title, artist: shown?.artist ?? track.artist,
    artists: shown ? [shown.artist] : track.artists.map(a => a.name), durationMs: track.duration_ms || undefined }
}

/** Подключить режим к открытому полноэкранному плееру (зовётся при создании компонента). */
export function useClipScreen(record: () => ClipTrack | null) {
  const ctl = clips.ctl
  $effect(() => {
    const r = record()
    untrack(() => ctl.setTrack(r))
  })
  $effect(() => {
    const changed = () => ctl.setVisible(document.visibilityState === 'visible')
    changed()
    document.addEventListener('visibilitychange', changed)
    return () => {
      document.removeEventListener('visibilitychange', changed)
      ctl.setVisible(false)
    }
  })
  $effect(() => {
    void offline.on
    untrack(() => ctl.networkChanged())
  })
  let was = untrack(() => player.playing)
  $effect(() => {
    const now = player.playing
    if (now && !was) untrack(() => ctl.sonarStarted())
    was = now
  })
}
