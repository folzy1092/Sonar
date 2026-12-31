// Сверка плеера с якорем комнаты. Смена вхождения отзывает старую загрузку сразу, без ожидания сети.
// Менять вместе с android core/rooms/RoomPlayback.kt и ios Core/Rooms/RoomPlayback.swift.
import { RoomDecks } from '../../player/blend/room-decks'
import { player } from '../../player/player.svelte'
import { account } from '../account.svelte'
import type { Track } from '../api'
import { anchorPosition, roomSpeed, type Room } from './room-core'
import { currentRef, planPlayback } from './room-playback'
import { roomContext, isRoomContext } from './room-context'
import { batchInput, type BatchInput } from './room-batch'

export const TICK_MS = 1000

export interface PlaybackDeps {
  resolve: (ref: string) => Promise<Track | null>
  serverNow: () => number
  blendReady?: (room: Room, ready: boolean) => void
}

function entry(room: Room): string | null {
  const item = room.queue[room.pos]
  return item ? (item.entry_id ?? String(room.pos)) + ':' + item.ref : null
}

export class RoomPlayback {
  private room: Room | null = null
  private timer: ReturnType<typeof setInterval> | null = null
  private startTimer: ReturnType<typeof setTimeout> | null = null
  private generation = 0
  private running: number | null = null
  private again = false
  private forceSeek = false
  private missing = false
  private refused?: {room: Room; at: number}

  private unavailable() {
    this.missing = true
    this.forceSeek = false
    const room = this.room
    if (!room || room.blend?.stage !== 'preparing') return
    const at = this.deps.serverNow()
    if (this.refused?.room === room && at - this.refused.at < 3000) return
    this.refused = {room, at}
    this.deps.blendReady?.(room, false)
  }
  private session = 0
  private intent = 0
  private claimed = false

  private mix = new RoomDecks({
    now: () => this.deps.serverNow(),
    answer: (room, ready) => this.deps.blendReady?.(room, ready),
    load: async (room, ref, cue) => {
      const generation = this.generation
      const track = await this.deps.resolve(ref)
      if (!track || track.ref !== ref || !this.owns(generation) || this.room?.blend?.id !== room.blend?.id) return null
      return player.loadRoomPair(roomContext(room.id), room.queue[room.pos].ref, track, cue)
    },
  })

  constructor(private deps: PlaybackDeps) {}

  get intentVersion() { return player.recommendationIntentGeneration }

  /** Personal queue before the shared room takes the playback slot. Only catalogue refs survive. */
  personalBatch(): BatchInput | null {
    if (!player.current || player.privateQueue || isRoomContext(player.context)) return null
    return batchInput(player.order.map(i => player.tracks[i]))
  }

  follow(room: Room, intent = this.intentVersion) {
    if (room.closed) {
      if (this.room?.id === room.id) this.stop()
      return
    }
    if (this.room && room.id !== this.room.id) this.stop()
    if (!this.room) {
      this.session = account.sessionGeneration
      this.intent = intent
      this.claimed = player.context === roomContext(room.id)
    }
    if (this.session !== account.sessionGeneration) return
    const changed = this.room && entry(this.room) !== entry(room)
    const promoted = changed && this.owns(this.generation) && this.mix.promote(room)
    if (changed || !room.blend || !this.owns(this.generation)) this.mix.stop()
    this.room = room
    if (changed) {
      this.generation++
      this.missing = this.forceSeek = false
      this.clearStart()
    }
    if (!this.owns(this.generation)) return
    if (player.context === roomContext(room.id)) {
      if (room.blend && !changed && !room.playing && this.deps.blendReady && !player.loading) this.mix.update(room, true)
      if ((changed && !promoted) || (!currentRef(room) && player.current)) player.resetRoom(roomContext(room.id), false)
      else if (!room.playing) player.pause()
    }
    this.timer ??= setInterval(() => void this.run(), TICK_MS)
    void this.run()
  }

  resyncNow() {
    if (!this.room || this.session !== account.sessionGeneration) return
    if (!this.owns(this.generation)) {
      this.generation++
      this.intent = player.recommendationIntentGeneration
      this.claimed = player.context === roomContext(this.room.id)
    }
    if (this.missing && player.context === roomContext(this.room.id)) player.resetRoom(player.context, false)
    this.missing = false
    this.forceSeek = true
    this.timer ??= setInterval(() => void this.run(), TICK_MS)
    void this.run()
  }

  stop() {
    this.mix.stop()
    // При первом запуске очищаем осиротевшую деку. Повторный stop уже ничем не владеет.
    const context = this.room ? roomContext(this.room.id) : this.generation === 0 ? player.context : null
    this.generation++
    this.room = null
    this.refused = undefined
    this.missing = this.forceSeek = this.claimed = this.again = false
    if (this.timer) clearInterval(this.timer)
    this.timer = null
    this.clearStart()
    if (context && isRoomContext(context) && player.context === context) {
      player.setRoomRate(null)
      player.resetRoom(context, true)
    }
  }

  private owns(generation: number) {
    return !!this.room && generation === this.generation && this.session === account.sessionGeneration &&
      (this.claimed ? player.context === roomContext(this.room.id) : this.intent === player.recommendationIntentGeneration)
  }

  private clearStart() {
    if (this.startTimer) clearTimeout(this.startTimer)
    this.startTimer = null
  }

  private async run() {
    const generation = this.generation
    if (!this.owns(generation)) { this.mix.stop(); return }
    if (this.running === generation) {
      this.again = true
      return
    }
    this.running = generation
    try {
      do {
        this.again = false
        await this.step(generation)
      } while (this.owns(generation) && this.again)
    } finally {
      if (this.running === generation) this.running = null
    }
  }

  private async step(generation: number) {
    const room = this.room
    if (!room) return
    const context = roomContext(room.id)
    const inRoom = player.context === context
    const local = { ref: inRoom ? (player.current?.ref ?? null) : null, positionMs: player.positionMs, durationMs: player.durationMs, playing: player.playing }
    const plan = planPlayback(room, local, this.deps.serverNow(), this.forceSeek)
    if (this.missing) return this.unavailable()
    if (!plan.load) this.forceSeek = false
    if (!plan.load && !inRoom) return
    if (plan.load) {
      const track = await this.deps.resolve(plan.load).catch(() => null)
      if (!this.owns(generation) || !this.room) return
      if (!track || track.ref !== plan.load) {
        this.unavailable()
        return
      }
      const restoring = player.pendingQueueRestore
      if (restoring) {
        await restoring
        if (!this.owns(generation) || !this.room) return
      }
      // За время поиска сервер мог прислать другой якорь того же вхождения.
      const loading = player.playList([track], 0, context, null, anchorPosition(this.room, this.deps.serverNow()))
      this.claimed = player.context === context
      if (this.claimed) player.setRoomRate(roomSpeed(this.room), roomSpeed(this.room))
      await loading
      if (!this.owns(generation)) return
      if (player.context === context && player.current?.ref === plan.load && !player.error) this.again = true
      else {
        this.unavailable()
      }
      return
    }
    this.clearStart()
    if (room.blend && this.deps.blendReady && !player.loading) this.mix.update(room, !room.playing)
    player.setRoomRate(plan.rate, roomSpeed(room))
    if (plan.seekMs !== null) player.seek(plan.seekMs, false)
    if (plan.startInMs !== null) {
      player.pause()
      this.startTimer = setTimeout(() => { if (this.owns(generation)) void this.run() }, plan.startInMs)
      return
    }
    if (plan.play && !player.playing && !this.missing) await player.play(false)
    else if (!plan.play && player.playing) player.pause()
  }
}
