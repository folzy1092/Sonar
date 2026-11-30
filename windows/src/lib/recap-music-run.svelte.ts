// Музыка итогов (docs/COMMUNITY.md Э7): запускает трек №1 периода через обычный плеер и при закрытии
// возвращает то, что играло до итогов. Выбор трека — чистая функция `recap-music.ts`.
import type { Recap } from './api'
import { offline } from './offline.svelte'
import { settings } from './settings.svelte'
import { player, type QueueSnapshot } from '../player/player.svelte'
import { fadeK, pickRecapTrack, RECAP_CONTEXT, RECAP_FADE_SEC, trackFromStat } from './recap-music'

const STEP_MS = 30
/** Затухание при закрытии короче входа: итоги уже ушли с экрана. */
const OUT_SEC = 0.8

class RecapMusic {
  /** Музыка итогов запущена и ждёт закрытия (идёт или стоит на паузе). */
  active = $state(false)
  /** Что играло до итогов: null — ничего. Держится, пока не возвращено (двойной клик, закрыть-открыть). */
  private before: QueueSnapshot | null = null
  private hasBefore = false
  private run = 0
  private k = 0
  private timer: ReturnType<typeof setTimeout> | null = null

  get enabled(): boolean {
    return settings.get('stats.recap_music')
  }

  toggle() {
    const on = !this.enabled
    settings.set('stats.recap_music', on)
    if (!on) void this.stop()
  }

  /** Включить трек №1 из `data`; повторный вызов на тех же итогах (листание) ничего не делает. */
  async start(data: Recap): Promise<void> {
    if (this.active || !this.enabled) return
    this.active = true
    const run = ++this.run
    if (!this.hasBefore) {
      this.before = player.snapshotQueue()
      this.hasBefore = true
      player.saveNow()
    }
    const tried = new Set<string>()
    this.k = 0
    player.setRecapFade(0)
    for (;;) {
      const stat = pickRecapTrack(data.top_tracks, (t) => offline.allows(t), tried)
      if (!stat || run !== this.run) break
      tried.add(stat.ref)
      const ctx = player.context
      const cur = player.current?.ref
      await player.playList([trackFromStat(stat)], 0, RECAP_CONTEXT, null)
      if (run !== this.run) return
      // трек выпал из очереди (playableQueue) и ничего не сменилось — следующий из топа
      if (player.context === ctx && player.current?.ref === cur && ctx !== RECAP_CONTEXT) continue
      // пока грузилось, пользователь включил своё — не перебиваем
      if (player.context !== RECAP_CONTEXT) return this.giveUp()
      if (!player.error) {
        void this.ramp('in', RECAP_FADE_SEC, run)
        return
      }
    }
    // играть нечем — итоги без музыки, прежнее состояние на месте (без текста ошибки)
    if (run === this.run) await this.stop(true)
  }

  /** Чужое включили поверх итогов: снимок не нужен, громкость обычная. */
  private giveUp() {
    this.active = false
    this.before = null
    this.hasBefore = false
    player.setRecapFade(1)
  }

  /** Закрыли итоги или выключили звук: плавно погасить и вернуть прежнюю очередь на паузе. */
  async stop(instant = false): Promise<void> {
    if (!this.active) return
    this.active = false
    const run = ++this.run
    if (player.context === RECAP_CONTEXT && !instant) await this.ramp('out', OUT_SEC, run)
    // перезапустили — снимок остаётся следующему start
    if (run !== this.run) return
    const snap = this.before
    this.before = null
    this.hasBefore = false
    // пока гасли, пользователь включил своё — не трогаем
    if (player.context === RECAP_CONTEXT) {
      if (snap) await player.restoreQueue(snap)
      else {
        player.pause()
        player.error = null
        // трек итогов дальше обычный: прослушивания, сохранение, автоплей
        player.context = null
      }
    }
    player.setRecapFade(1)
  }

  /** Плавное изменение множителя громкости; промис — когда закончили (или прервали новым запуском). */
  private ramp(dir: 'in' | 'out', sec: number, run: number): Promise<void> {
    if (this.timer) clearTimeout(this.timer)
    const t0 = performance.now()
    const from = dir === 'in' ? 1 : this.k
    return new Promise((done) => {
      const step = () => {
        const t = (performance.now() - t0) / (sec * 1000)
        this.k = fadeK(t, dir) * from
        player.setRecapFade(this.k)
        if (t < 1 && run === this.run) this.timer = setTimeout(step, STEP_MS)
        else done()
      }
      step()
    })
  }
}

export const recapMusic = new RecapMusic()
