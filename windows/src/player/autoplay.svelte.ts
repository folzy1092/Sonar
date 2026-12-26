// Автоплей похожих как в SoundCloud («Autoplay related tracks»): любая очередь — поиск, Любимые,
// плейлист, альбом, исполнитель — не обрывается. Когда до конца остаётся меньше трёх треков,
// в конец заранее дописываются похожие (их видно в «Далее» отдельным блоком под тумблером), и так
// дальше, пока слушаешь. Похожие ищутся от последнего трека очереди и от случайного трека из
// твоей части очереди — чтобы продолжение держалось темы плейлиста, а не уплывало по цепочке.
// Тумблер — `general.similar_autoplay` (в панели «Далее» и в Настройки → Очередь); выключил —
// ещё не игравшие похожие убираются. В своей волне не работает: она и так бесконечная.
// В офлайне похожих не ищем: дописываются случайные треки из скачанного и локального (`docs/OFFLINE.md`).
import { untrack } from 'svelte'
import { api, type Track } from '../lib/api'
import { account } from '../lib/account.svelte'
import { settings } from '../lib/settings.svelte'
import { player } from './player.svelte'
import { WAVE_CONTEXT, wave } from './my-wave.svelte'
import { isPartyContext } from './blend/party-core'
import { isRoomContext } from '../lib/rooms/room-context'
import { t } from '../lib/i18n.svelte'
import { isLocalRef, parseRef, type ServiceId } from '../lib/services'
import { offline } from '../lib/offline.svelte'
import { autoplayFromPool } from '../lib/offline-core'
import { RECAP_CONTEXT } from '../lib/recap-music'
import { artistTaste } from '../lib/artist-prefs.svelte'

/** Догружать, когда до конца очереди осталось меньше стольких треков. */
const LEFT = 3
/** Сколько похожих дописывать за раз. */
const BATCH = 10
/** Сколько похожих спрашивать у каждого сида. */
const PER_SEED = 20

/**
 * Ключ записи для автоплея; зеркало в ios/Sonar/Playback/Autoplay.swift.
 * Полные имена и названия: суффиксы ремиксов, версии и знаки не выкидываем.
 */
type Recording = {
  key: string
  duration: number
  service: ServiceId
  /** null — явно подписанный перезалив, не независимо подтверждённое имя артиста. */
  artistRef: string | null
}

const normalizeCredit = (s: string) => s.normalize('NFC').toLowerCase().trim().replace(/\s+/g, ' ')
const recordingKey = (artist: string, title: string) => JSON.stringify([artist, title])
// Как TrackMatch.maxDurationDiffMs / providers/matching.rs.
const RECORDING_DURATION_DIFF_MS = 3_000

function recordingKeys(t: Track): Recording[] {
  const source = parseRef(t.ref)
  const artist = t.artists[0]
  const credit = parseRef(artist?.ref)
  if (!Number.isSafeInteger(t.duration_ms) || t.duration_ms <= 0 ||
      !source?.service.implemented || source.kind !== 'track' || source.service.id === 'local' ||
      !artist || credit?.kind !== 'artist' || credit.service.id !== source.service.id ||
      artist.ref.endsWith(':') || artist.ref.endsWith(':0')) return []
  const name = normalizeCredit(artist.name)
  const title = normalizeCredit(t.title)
  if (!name || !title) return []
  const service = source.service.id
  const result: Recording[] = [{ key: recordingKey(name, title), duration: t.duration_ms, service, artistRef: artist.ref }]
  if (service === 'sc') {
    // Только один явный «Артист — Трек». Два таких предположения друг друга не подтверждают.
    const [who, song, ...more] = title.split(/\s+[-–—]\s+/)
    if (who && song && more.length === 0)
      result.push({ key: recordingKey(who, song), duration: t.duration_ms, service, artistRef: null })
  }
  return result
}

function sameRecording(a: Recording, b: Recording): boolean {
  if (Math.abs(a.duration - b.duration) > RECORDING_DURATION_DIFF_MS) return false
  if (a.artistRef === null || b.artistRef === null) return a.artistRef !== b.artistRef
  return a.service !== b.service || a.artistRef === b.artistRef
}

/**
 * Похожие для продолжения: чередуются списки от разных сидов, без треков, которые уже есть в
 * очереди, без 👎, без артистов «Никогда» (`never`), недоступных и повторов; не больше `n`.
 * Дубли записи отсеиваем только из новых похожих, не из самой очереди.
 */
export function freshSimilar(
  lists: Track[][],
  inQueue: readonly Track[],
  disliked: (ref: string) => boolean,
  n: number,
  never: (t: Track) => boolean = () => false,
): Track[] {
  const seen = new Set(inQueue.map((t) => t.ref))
  const recordings = new Map<string, Recording[]>()
  const remember = (r: Recording) => {
    const bucket = recordings.get(r.key)
    if (bucket) bucket.push(r)
    else recordings.set(r.key, [r])
  }
  for (const t of inQueue) if (t.available !== false) recordingKeys(t).forEach(remember)
  const out: Track[] = []
  const longest = Math.max(0, ...lists.map((l) => l.length))
  for (let i = 0; i < longest && out.length < n; i++) {
    for (const list of lists) {
      const t = list[i]
      if (!t || t.available === false || disliked(t.ref) || seen.has(t.ref) || never(t)) continue
      const keys = recordingKeys(t)
      if (keys.some((key) => recordings.get(key.key)?.some((other) => sameRecording(key, other)))) continue
      seen.add(t.ref)
      keys.forEach(remember)
      out.push(t)
      if (out.length >= n) break
    }
  }
  return out
}

/** Сиды: последний трек очереди и случайный трек из твоей (не автоплейной) части. Файлы с
 *  компьютера (`local:…`) не годятся — похожих у них нет, берётся последний трек сервиса. */
export function autoplaySeeds(queue: Track[], auto: Set<string>, rand = Math.random,
                              indices?: ReadonlySet<number>, order?: readonly number[]): Track[] {
  const usable = queue.map((t,i) => ({ t, i })).filter(({ t }) => t && !isLocalRef(t.ref))
  const last = usable.at(-1)?.t
  if (!last) return []
  const own = usable.filter(({ t, i }) =>
    t.ref !== last.ref && !(indices?.has(order?.[i] ?? i) ?? auto.has(t.ref))).map(({ t }) => t)
  const extra = own.length ? own[Math.floor(rand() * own.length)] : null
  return extra ? [last, extra] : [last]
}

class Autoplay {
  loading = $state(false)
  /** Очередь, на которой похожих не нашлось, — не долбить сервис, пока она не изменится. */
  private dead = ''
  private started = false
  private pending: { key: string } | null = null

  private key() {
    const last = player.order.at(-1)
    return JSON.stringify([account.sessionGeneration, offline.on, player.context, player.order.length,
      last === undefined ? null : player.entryIds[last], last === undefined ? null : player.tracks[last]?.ref])
  }

  private eligible() {
    return this.on && !player.fixedTempoActive && player.context !== WAVE_CONTEXT &&
      player.context !== RECAP_CONTEXT && !isPartyContext(player.context) && !isRoomContext(player.context) &&
      player.repeat !== 'one'
  }

  get on() {
    return settings.get('general.similar_autoplay')
  }

  set(on: boolean) {
    if (!on) this.clearPending()
    settings.set('general.similar_autoplay', on)
  }

  init() {
    if (this.started) return
    this.started = true
    $effect.root(() => {
      $effect(() => {
        // повтор очереди не мешает: при включённом тумблере после очереди идут похожие, а не круг
        // заново (жалоба владельца 2026-11-16); не трогаем только повтор одного трека
        // в сете следующий подбирает сам сет (blend/party.svelte.ts), в комнате очередь общая и её ведёт сервер
        if (!this.eligible() || !player.current || player.order.length - 1 - player.pos >= LEFT) {
          this.clearPending()
          return
        }
        const key = this.key()
        untrack(() => void this.fill(key))
      })
      // выключили — ещё не игравшие похожие уходят из «Далее»
      $effect(() => {
        if (!this.on) untrack(() => player.dropAuto())
      })
    })
  }

  private clearPending() {
    this.pending = null
    this.loading = false
    this.dead = ''
  }

  private async fill(key = this.key()) {
    if (!this.eligible() || key === this.dead || key === this.pending?.key) return
    const request = { key }
    this.pending = request
    this.loading = true
    const current = () => this.pending === request && this.eligible() && this.key() === key
    try {
      let next: Track[]
      if (offline.on) {
        const pool = await offline.pool()
        if (!current()) return
        next = autoplayFromPool(
          pool.filter((t) => !artistTaste.isNever(t)),
          new Set(player.tracks.map((t) => t.ref)),
          (r) => wave.isDisliked(r),
          BATCH,
        )
      } else {
        const queue = player.order.map((i) => player.tracks[i])
        const seeds = autoplaySeeds(queue, player.autoRefs, Math.random, player.autoIndices, player.order)
        if (!seeds.length) return
        const lists = await Promise.all(seeds.map((s) => api.similarTracks(s.ref, PER_SEED).catch(() => [] as Track[])))
        if (!current()) return
        next = freshSimilar(lists, player.tracks, (r) => wave.isDisliked(r), BATCH, (t) => artistTaste.isNever(t))
      }
      if (next.length) await player.addToQueue(next, false, true)
      else this.dead = key
    } finally {
      if (this.pending === request) {
        this.loading = false
        this.pending = null
      }
    }
  }
}

export const autoplay = new Autoplay()

/** Трек из поиска, как в SoundCloud: играет он, а следом — похожие на него (автоплей допишет). */
export async function playStation(track: Track, context: string | null = 'search') {
  await player.playList([track], 0, context, t('Похожее на «{title}»', { title: track.title }))
}
