// Хост сведения для настоящего плеера (docs/BLEND.md §6.5): грузит B во второй <audio> на паузе и с нулём
// громкости, держит его hls.js, освобождает деки и отдаёт плееру «играющий дек» без `load()`.
// Сам плеер — через узкий `HostSide`, чтобы player.svelte.ts не разрастался.

import { nativeMacAudio } from '../mac-output'
import { playbackDuration, streamExtent } from '../truncated'
import { isLocalRef } from '../../lib/services'
import { privateSession } from '../../lib/private-session.svelte'
import Hls from 'hls.js'
import { releaseMse } from '../mse/mse-stream'
import { api, type StreamUrl, type Track, type TrackSound } from '../../lib/api'
import { importScopeEpoch } from '../../lib/import-scope'
import { settings } from '../../lib/settings.svelte'
import { tempo } from '../tempo.svelte'
import type { BlendAnalysis } from './analysis'
import type { BlendEventInfo, BlendHost, BlendSettings, BlendVocalSnapshot, OwnSound } from './controller.svelte'
import { restDeck } from './automation'
import type { DeckChain } from './deck-chain'
import { blendRatings } from './ratings.svelte'
import { pairNotes } from './pair-notes.svelte'
import { blendSettings } from './settings'
import { type DeckSnap, formatEvent, writeTrace } from './trace'

export interface PlayerDeck {
  fullSource?: boolean
  extent?(): { state: 'preview' | 'unknown' | 'full'; durationMs: number }
  startDelay?: number
  el: HTMLAudioElement
  chain: DeckChain
}

/** Что хосту нужно от плеера. */
export interface HostSide {
  ctx(): AudioContext | null
  startDelay?(el: HTMLAudioElement): number
  /** Дек, который сейчас не текущий. */
  otherDeck(): HTMLAudioElement | null
  chain(el: HTMLAudioElement): DeckChain | undefined
  analysis(ref: string): BlendAnalysis | null
  vocals?(ref: string): BlendVocalSnapshot | undefined
  /** B стал текущим; вернуть hls.js прежнего дека, чтобы хост освободил его вместе с деком. */
  promote(el: HTMLAudioElement, hls: Hls | null, stream: StreamUrl, track: Track, listenedMs: number, savedSound?: TrackSound | null, privacy?: number | null): Hls | null
  targetRate?(el: HTMLAudioElement): number | undefined
  hold(on: boolean): void
  /** Фатальная ошибка hls.js у загруженного B. */
  deckError(el: HTMLAudioElement): void
  /** Поток в дек на паузе с позиции `atSec` (hls.js или файл) — тот же путь, что у своего дека плеера. */
  mount(el: HTMLAudioElement, stream: StreamUrl, atSec: number): Promise<Hls | null>
  /** Для журнала перехода: `playing` / `paused` / `waiting(<причина>)` / `buffering` по событиям элемента. */
  deckState?(el: HTMLAudioElement): string
  /** Для журнала: сервис резерва, если трек этого дека играет не со своего; иначе `null`. */
  via?(el: HTMLAudioElement): string | null
  /** Сведение отключено дистанционно (`remoteFlags`): идущий переход доигрывает, новый не начинается. */
  disabledRemotely?(): boolean
}

/** Сколько ждать, пока B будет готов играть, мс: дольше — переход не успеет, будет кроссфейд. */
const LOAD_TIMEOUT_MS = 10_000

interface Held {
  privacy?: number | null
  hls: Hls | null
  stream: StreamUrl | null
  track: Track | null
}

/** Характер сведения и автоматические параметры — для плана перехода (контроллер и сет). */
export function currentBlendSettings(): BlendSettings {
  const base = blendSettings(settings.get('audio.blend_type'))
  return { ...base, ratings: blendRatings.balance }
}

/** Свой звук трека так, как его применит `tempo.trackChanged`: «Для этого трека» или общий (с «Запомнить»). */
export function ownSound(s: TrackSound | null, keep: boolean, cur: OwnSound): OwnSound {
  if (s) return { rate: s.rate, pitch: s.pitch, linked: s.linked }
  return keep ? cur : { rate: 1, pitch: 0, linked: cur.linked }
}

function silence(chain: DeckChain, ctx: AudioContext) {
  const g = chain.gain.gain
  g.cancelScheduledValues(ctx.currentTime)
  g.setValueAtTime(0, ctx.currentTime)
}

function stop(el: HTMLAudioElement, hls: Hls | null) {
  el.pause()
  hls?.destroy()
  releaseMse(el)
  el.removeAttribute('src')
  el.load()
}

/** Дек готов играть с нужного места (или ошибка / таймаут). */
function ready(el: HTMLAudioElement, hls: Hls | null): Promise<void> {
  return new Promise((resolve, reject) => {
    const done = (ok: boolean) => {
      clearTimeout(timer)
      el.removeEventListener('canplay', onReady)
      el.removeEventListener('error', onFail)
      hls?.off(Hls.Events.ERROR, onHls)
      if (ok) resolve()
      else reject(new Error('blend: deck B not ready'))
    }
    const onReady = () => done(true)
    const onFail = () => done(false)
    const onHls = (_e: unknown, data: { fatal: boolean }) => {
      if (data.fatal) done(false)
    }
    const timer = setTimeout(onFail, LOAD_TIMEOUT_MS)
    if (el.readyState >= HTMLMediaElement.HAVE_FUTURE_DATA) return done(true)
    el.addEventListener('canplay', onReady)
    el.addEventListener('error', onFail)
    hls?.on(Hls.Events.ERROR, onHls)
  })
}

export function createBlendHost(side: HostSide): BlendHost<Track, PlayerDeck> {
  const held = new Map<HTMLAudioElement, Held>()
  // A prepared handle belongs to one load, not to the reusable element or queue entry.
  const leases = new WeakMap<PlayerDeck, Held>()

  function release(deck: PlayerDeck, onStep?: (step: 'stopped' | 'released', opMs: number) => void) {
    const h = held.get(deck.el)
    const lease = leases.get(deck)
    if (lease && lease !== h) return
    held.delete(deck.el)
    // плеер уже играет в этот дек (кроссфейд забрал его, пока B грузился): свой поток и ручки не трогаем,
    // снимаем только hls.js B — он чистит `src`, лишь если тот ещё его собственный
    if (side.otherDeck() !== deck.el) return h?.hls?.destroy()
    const t0 = performance.now()
    stop(deck.el, h?.hls ?? null)
    onStep?.('stopped', performance.now() - t0)
    const t1 = performance.now()
    const ctx = side.ctx()
    if (ctx) restDeck(deck.chain, ctx.sampleRate / 2, ctx.currentTime)
    onStep?.('released', performance.now() - t1)
  }

  /** Снимок дека для журнала (docs/BLEND_DIAG.md): только то, что есть, остальное — «нет». */
  function snap(deck: PlayerDeck | null, track: Track): DeckSnap {
    const ref = track.ref
    const base = { title: track.title || null, artist: track.artist || null, ref, bpm: side.analysis(ref)?.bpm ?? null }
    if (!deck) return { ...base, via: null, pos: null, dur: null, rate: null, preserves: null, vol: null, state: 'none' }
    const el = deck.el
    // у отпущенного дека нет источника: время файла ничего не значит
    const loaded = !!(el.currentSrc || el.getAttribute('src'))
    const dur = Number.isFinite(el.duration) && el.duration > 0 ? el.duration : null
    const state = !loaded ? 'released' : el.paused ? 'paused' : (side.deckState?.(el) ?? 'playing')
    return {
      ...base,
      via: held.get(el)?.stream?.via?.service ?? side.via?.(el) ?? null,
      pos: loaded && Number.isFinite(el.currentTime) ? el.currentTime : null,
      dur: loaded ? dur : null,
      rate: el.playbackRate,
      preserves: el.preservesPitch,
      vol: deck.chain.gain.gain.value,
      state,
    }
  }

  function event(name: string, extra: string, info?: BlendEventInfo<Track, PlayerDeck>) {
    if (!info) return
    const a = snap(info.deckA, info.a)
    const b = snap(info.deckB, info.b)
    const decks = [info.deckA, info.deckB].filter((d) => d && !d.el.paused).length
    const line = formatEvent(name, { ...info, decks }, a, b, extra)
    writeTrace(line, name === 'TRANSITION_CROSSFADE_PROGRESS')
  }

  async function load(track: Track, startSec: number): Promise<PlayerDeck | null> {
    const ctx = side.ctx()
    const el = side.otherDeck()
    const chain = el && side.chain(el)
    if (!ctx || !el || !chain) return null
    silence(chain, ctx)
    const mine: Held = { hls: null, stream: null, track }
    const previous = held.get(el)
    held.set(el, mine)
    previous?.hls?.destroy()
    const ours = () => held.get(el) === mine
    // дек стал текущим у плеера (обычный кроссфейд, пока B грузился) — в него больше не лезем
    const stale = () => !ours() || side.otherDeck() !== el
    const drop = () => {
      if (ours()) release({ el, chain })
      return null
    }
    try {
      const stream = await api.streamUrl(track.ref, track)
      if (stale()) return drop()
      mine.stream = stream
      const extent = () => {
        const durationMs = playbackDuration(el.duration * 1000, nativeMacAudio && isLocalRef(track.ref) ? track.duration_ms : undefined)
        return { state: streamExtent(track.duration_ms, durationMs, stream.preview === true), durationMs }
      }
      // Explicit previews must not even mount at the planned DJ position.
      // Return the owned, silent lease so the controller chooses straight handoff.
      if (stream.preview === true) {
        const deck: PlayerDeck = { el, chain, fullSource: false, extent: () => ({ state: 'preview', durationMs: 0 }) }
        leases.set(deck, mine)
        return deck
      }
      const hls = await side.mount(el, stream, Math.max(0, startSec))
      if (stale()) {
        hls?.destroy()
        return drop()
      }
      mine.hls = hls
      mine.stream = stream
      await ready(el, hls)
      if (stale()) return drop()
      hls?.on(Hls.Events.ERROR, (_e, data) => {
        if (data.fatal) side.deckError(el)
      })
      const startDelay = stream.kind === 'hls' ? 0 : side.startDelay?.(el)
      const deck = { el, chain, startDelay, extent, fullSource: !stream.preview && !stream.via && (stream.kind !== 'hls' || !!hls) }
      leases.set(deck, mine)
      return deck
    } catch {
      return drop()
    }
  }

  return {
    now: () => side.ctx()?.currentTime ?? 0,
    get backgroundClock() { return nativeMacAudio && document.hidden ? side.ctx() : null },
    get nyquist() {
      return (side.ctx()?.sampleRate ?? 48_000) / 2
    },
    settings: currentBlendSettings,
    // Если вычисление отпечатка задерживается, играем обычный план без уточнения.
    async feedback(a, b) {
      let timer: ReturnType<typeof setTimeout> | undefined
      const skip = new Promise<undefined>(resolve => { timer = setTimeout(() => resolve(undefined), 100) })
      try { return await Promise.race([pairNotes.bind(a, b), skip]) }
      finally { clearTimeout(timer) }
    },
    feedbackRevision: () => pairNotes.version,
    analysis: (ref) => side.analysis(ref),
    vocals: (ref) => side.vocals?.(ref),
    sound: async (ref) => {
      // не текущие значения: у A может быть свой звук, а B его не получит (tempo.trackChanged вернёт общий)
      const scope = importScopeEpoch()
      const value = await api.trackSound(ref).catch(() => undefined)
      const savedSound = value === undefined || scope !== importScopeEpoch() ? undefined : { value, scope }
      return { ...ownSound(savedSound?.value ?? null, tempo.keep, tempo.nextSound), savedSound }
    },
    load,
    firstPlay(deck) {
      const h = leases.get(deck)
      if (h && h === held.get(deck.el) && h.privacy === undefined) h.privacy = privateSession.mark()
    },
    promote(deck, listenedMs, sound) {
      const h = held.get(deck.el)
      if (!h?.stream || !h.track || leases.get(deck) !== h) return
      held.delete(deck.el)
      const savedSound = sound.savedSound?.scope === importScopeEpoch() ? sound.savedSound.value : undefined
      const oldHls = side.promote(deck.el, h.hls, h.stream, h.track, listenedMs, savedSound, h.privacy ?? null)
      // прежний текущий дек контроллер отпустит через `release` — вместе с его hls.js
      const prev = side.otherDeck()
      if (prev) held.set(prev, { hls: oldHls, stream: null, track: null })
    },
    release,
    targetRate: (deck) => side.targetRate?.(deck.el),
    hold: (on) => side.hold(on),
    event,
    rejectedExtent(track, deck, analysisMs, durationMs, state) {
      const via = held.get(deck.el)?.stream?.via?.service ?? side.via?.(deck.el) ?? 'own'
      const source = held.get(deck.el)?.stream?.signal?.service ?? (via === 'own' ? track.ref.split(':')[0] : via)
      writeTrace(`BLEND EXTENT_REJECTED ref=${track.ref} source=${source} via=${via} state=${state} expected_ms=${Math.round(track.duration_ms)} analysis_ms=${Math.round(analysisMs)} deck_ms=${Math.round(durationMs)}`)
    },
    disabledRemotely: () => side.disabledRemotely?.() ?? false,
  }
}
