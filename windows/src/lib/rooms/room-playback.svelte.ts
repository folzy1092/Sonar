// Плеер под комнату: каждые `TICK_MS` и на каждое новое состояние сверяем плеер с якорем и делаем то, что скажет
// `planPlayback` (загрузить трек, включить / поставить на паузу, перемотать, подстроить скорость). Звук, эквалайзер и
// эффекты у каждого свои; скорость в комнате — 1× (или ±3 % на подстройку). Правила — `room-playback.ts`, `room-sync.ts`.
// Менять в обоих местах: android core/rooms/RoomPlayback.kt, ios Core/Rooms/RoomPlayback.swift.
import { player } from '../../player/player.svelte'
import type { Track } from '../api'
import type { Room } from './room-core'
import { planPlayback } from './room-playback'
import { roomContext, isRoomContext } from './room-context'

export const TICK_MS = 1000

export interface PlaybackDeps {
  /** Карточка трека по ref (кэш, потом сервис); нет — null, трек у нас пропускается. */
  resolve: (ref: string) => Promise<Track | null>
  /** Часы сервера сейчас. */
  serverNow: () => number
}

export class RoomPlayback {
  private room: Room | null = null
  private timer: ReturnType<typeof setInterval> | null = null
  private startTimer: ReturnType<typeof setTimeout> | null = null
  private busy = false
  private again = false
  /** «Синхронизировать» нажата: ближайший шаг перематывает на якорь, даже если расхождение мелкое. */
  private forceSeek = false
  /** Ref, который не удалось найти: не долбим сервис каждую секунду, пока трек в комнате не сменится. */
  private missing: string | null = null

  constructor(private deps: PlaybackDeps) {}

  /** Следовать за комнатой; новый снимок — сразу сверка. */
  follow(room: Room) {
    this.room = room
    if (room.closed) return this.stop()
    this.timer ??= setInterval(() => void this.run(), TICK_MS)
    void this.run()
  }

  /** Жёсткая подстройка прямо сейчас: на якорь лидера, не дожидаясь секундного тика (кнопка «Синхронизировать»). */
  resyncNow() {
    if (!this.room) return
    this.forceSeek = true
    void this.run()
  }

  /** Вышли из комнаты или её закрыли: плеер останавливаем, если он играл под комнату. */
  stop() {
    this.room = null
    this.forceSeek = false
    if (this.timer) clearInterval(this.timer)
    this.timer = null
    this.clearStart()
    player.setRoomRate(null) // скорость и тон — снова из меню скорости
    if (isRoomContext(player.context)) {
      player.pause()
      player.context = null // это уже не «комната»: автоплей, повтор и волна работают как обычно
      player.contextTitle = null
    }
  }

  private clearStart() {
    if (this.startTimer) clearTimeout(this.startTimer)
    this.startTimer = null
  }

  private async run() {
    if (this.busy) {
      this.again = true
      return
    }
    this.busy = true
    try {
      do {
        this.again = false
        await this.step()
      } while (this.again)
    } finally {
      this.busy = false
    }
  }

  private async step() {
    const room = this.room
    if (!room) return
    const inRoom = player.context === roomContext(room.id)
    const local = { ref: inRoom ? (player.current?.ref ?? null) : null, positionMs: player.positionMs, durationMs: player.durationMs, playing: player.playing }
    const plan = planPlayback(room, local, this.deps.serverNow(), this.forceSeek)
    // флаг гасим, когда шаг дошёл до плеера: пока трек грузится (план просит `load`), просьба ждёт
    if (!plan.load) this.forceSeek = false
    // нечего грузить, а в плеере не комната (комната пустая, лидер ждёт): чужую музыку не трогаем
    if (!plan.load && !inRoom) return
    if (plan.load) {
      // трека не достать (не нашли / плеер не взял) — просьба «Синхронизировать» уходит вместе с ним, а не ждёт до следующего трека
      if (plan.load === this.missing) {
        this.forceSeek = false
        return
      }
      const track = await this.deps.resolve(plan.load)
      if (this.room !== room) return // пока искали, комната сменилась
      if (!track) {
        this.missing = plan.load
        this.forceSeek = false
        return
      }
      this.missing = null
      await player.playList([track], 0, roomContext(room.id))
      // плеер мог не взять трек (файл пропал, офлайн) — тогда не крутимся по кругу
      if (player.current?.ref === plan.load) this.again = true // трек загрузился — теперь подгоняем позицию
      else {
        this.missing = plan.load
        this.forceSeek = false
      }
      return
    }
    this.clearStart()
    player.setRoomRate(plan.rate)
    if (plan.seekMs !== null) player.seek(plan.seekMs)
    if (plan.startInMs !== null) {
      player.pause()
      this.startTimer = setTimeout(() => void this.run(), plan.startInMs)
      return
    }
    if (plan.play && !player.playing) await player.play()
    else if (!plan.play && player.playing) player.pause()
  }
}
