import { blendFrame, matchesBlend } from '../../lib/rooms/room-blend'
import type { Room } from '../../lib/rooms/room-core'
import type { PlayerDeck } from './player-host'

export interface RoomDeckPair {
  a: PlayerDeck
  b: PlayerDeck
  valid(): boolean
  release(): void
  firstPlay(): void
  promote(listenedMs: number): boolean
}

function gain(deck: PlayerDeck, value: number, ms = 12) {
  const level = deck.chain.gain.gain
  const now = deck.chain.gain.context.currentTime
  level.cancelScheduledValues(now)
  level.setValueAtTime(level.value, now)
  level.linearRampToValueAtTime(value, now + ms / 1000)
}

/** Одна аренда B. Личную очередь и обычный кроссфейд этот переход не меняет. */
export class RoomDecks {
  private key = ''
  private pair: RoomDeckPair | null = null
  private room: Room | null = null
  private held = false
  private timer: ReturnType<typeof setTimeout> | null = null
  private started = false
  private epoch = 0
  private ready: boolean | undefined
  private reported = -1
  private reportedAt = 0
  private playing = false

  constructor(private deps: {
    now(): number
    load(room: Room, ref: string, cue: number): Promise<RoomDeckPair | null>
    answer(room: Room, ready: boolean): void
  }) {}

  update(room: Room, held: boolean) {
    const p = room.blend
    if (!p || room.closed || p.stage === 'unavailable' || !matchesBlend(room, p.a_end_ms, p.b_end_ms)) {
      this.stop()
      return
    }
    const key = room.id + ':' + p.id
    const changed = this.key !== key
    if (changed) this.stop()
    this.room = room
    this.held = held
    if (changed) {
      this.key = key
      const generation = this.epoch
      void this.deps.load(room, room.queue[room.pos+1].ref, p.b_in_ms).catch(() => null).then(pair => {
        if (generation !== this.epoch) return pair?.release()
        this.pair = pair
        this.ready = !!pair && pair.valid() && matchesBlend(room, Math.round(pair.a.el.duration * 1000), Math.round(pair.b.el.duration * 1000))
        if (!this.ready) this.drop()
        this.sync()
      })
    } else this.sync()
  }

  private sync() {
    this.clearTimer()
    const r = this.room
    const p = r?.blend
    if (!r || !p || this.ready === undefined) return
    if (p.stage === 'preparing') {
      const pair = this.pair
      if (this.ready && (!pair || !pair.valid() || pair.b.el.error ||
          !matchesBlend(r, Math.round(pair.a.el.duration * 1000), Math.round(pair.b.el.duration * 1000)))) {
        this.ready = false
        this.reported = -1
        this.drop()
      }
      if (this.reported !== r.rev || this.deps.now() - this.reportedAt >= 3000) {
        this.reportedAt = this.deps.now()
        this.reported = r.rev
        this.deps.answer(r, this.ready)
      }
      return
    }
    const pair = this.pair
    if (!pair) return
    if (!pair.valid()) return this.stop()
    const { a, b } = pair
    const now = this.deps.now()
    const frame = blendFrame(r, now, Math.round(a.el.duration * 1000), Math.round(b.el.duration * 1000), this.held)
    if (!frame || b.el.error) return this.stop()
    if (!frame.runB) {
      b.el.pause()
      if (!frame.finished) gain(a, 1)
      gain(b, 0)
      if (r.playing && !this.held && p.start_ms !== null && now < p.start_ms) {
        this.timer = setTimeout(() => this.sync(), Math.ceil(p.start_ms - now))
      }
      return
    }
    if (b.el.paused && !this.playing) {
      this.playing = true
      if (!this.started) pair.firstPlay()
      b.el.currentTime = frame.bMs / 1000
      b.el.playbackRate = 1
      const epoch = this.epoch
      void b.el.play().then(() => {
        if (epoch !== this.epoch) return
        this.playing = false
        this.started = true
        this.sync()
      }, () => { if (epoch === this.epoch) this.stop() })
      return
    }
    if (this.playing) return
    if (!b.el.seeking && Math.abs(b.el.currentTime * 1000 - frame.bMs) > 180) b.el.currentTime = frame.bMs / 1000
    // При нехватке данных B не гасим единственную звучащую деку.
    const buffered = !b.el.seeking && b.el.readyState >= 3
    gain(a, buffered ? frame.aGain : 1, 25)
    gain(b, buffered ? frame.bGain : 0, 25)
    if (!frame.finished || !buffered) this.timer = setTimeout(() => this.sync(), 25)
  }

  /** Принят переход именно к согласованной B. Не перезагружаем уже звучащий дек. */
  promote(next: Room): boolean {
    const { room, pair } = this
    if (!room?.blend || !pair || !this.started || this.held || !pair.valid() || pair.b.el.paused ||
        next.id !== room.id || !next.playing || next.closed || next.rev <= room.rev ||
        next.queue[next.pos]?.entry_id !== room.blend.b || next.anchor.position_ms < room.blend.b_in_ms + room.blend.duration_ms ||
        Math.abs(next.anchor.position_ms - pair.b.el.currentTime * 1000) > 1200) return false
    gain(pair.b, 1)
    if (!pair.promote(Math.max(0, pair.b.el.currentTime * 1000 - room.blend.b_in_ms))) return false
    this.pair = null
    this.stop()
    return true
  }

  private clearTimer() {
    if (this.timer !== null) clearTimeout(this.timer)
    this.timer = null
  }

  private drop() {
    if (this.pair?.valid()) gain(this.pair.a, 1)
    this.pair?.release()
    this.pair = null
  }

  stop() {
    this.clearTimer()
    this.epoch++
    this.drop()
    this.room = null
    this.key = ''
    this.playing = this.started = false
    this.reported = -1
    this.ready = undefined
  }
}
