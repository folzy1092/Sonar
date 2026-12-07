// «Слушать вместе с той же секунды»: трек друга из «Сейчас слушают друзья» (Главная) и «Сейчас» («Сообщество») —
// одно место, где досчитывается секунда (поток грузится 1–3 с, секунда — на момент, когда трек загрузился).
import { friends } from './friends.svelte'
import { livePosition, type NowFriend } from './friends-core'
import { asTrack } from './home-server.svelte'
import { player } from '../player/player.svelte'

export async function joinFriend(f: NowFriend) {
  const np = f.now_playing
  if (!np) return
  await player.playList([asTrack({ ref: np.ref, title: np.title, artist: np.artist, cover_url: np.cover_url, duration_ms: np.duration_ms })], 0, `friend:${f.user.username}`, f.user.display_name)
  player.seek(livePosition(np, friends.serverNow, Date.now() - friends.receivedAt))
}
