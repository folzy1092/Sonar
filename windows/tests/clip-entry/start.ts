import '../../src/app.css'
import { mount, unmount } from 'svelte'
import LocalVideoControls from '../../src/components/LocalVideoControls.svelte'
import YouTubeLink from '../../src/components/YouTubeLink.svelte'
import { deviceVideo } from '../../src/lib/local-video/device.svelte'
import { clips } from '../../src/lib/clips/session.svelte'
import { remoteFlags } from '../../src/lib/remote-flags.svelte'
import { lyrics } from '../../src/lyrics/lyrics.svelte'
import { player } from '../../src/player/player.svelte'
import TrackMenu from '../../src/app/TrackMenu.svelte'
import FullPlayer from '../../src/player/FullPlayer.svelte'
import { api, type Track } from '../../src/lib/api'
const fixtures = ['sc:42', 'sc:44'].map(ref => ({ref, title:ref, artist:'Fixture', artists:[], duration_ms:80_000, cover_url:null}) as Track)
player.tracks = fixtures; player.order = [0,1]; player.pos = 0
const opened: string[] = []
api.openUrl = async u => { opened.push(u) }
// W4. У этих компонентов больше нет входа в меню. Для проверки используем то же
// состояние плеера, но монтируем их отдельно, только по запросу теста.
function showVideoComponents() {
  const target = document.createElement('dialog')
  target.setAttribute('aria-label', 'Проверка компонентов')
  document.body.append(target)
  const props = { trackRef: player.current!.ref }
  const link = mount(YouTubeLink, { target, props })
  const local = mount(LocalVideoControls, { target, props })
  target.addEventListener('close', () => {
    void unmount(link)
    void unmount(local)
    target.remove()
  }, { once: true })
  target.showModal()
}

Object.assign(window, {fixture: {player, opened, lyrics, api, clips, deviceVideo, remoteFlags, showVideoComponents}})
mount(FullPlayer, {target: document.querySelector('#fixture')!})
mount(TrackMenu, {target: document.body})

// Used only by the rate smoke: drive the real player and hold one stream request to exercise the exact async gap.
function rateFixture(url: string) {
  const internal = player as unknown as { audio: HTMLAudioElement; listen(el: HTMLAudioElement): void }
  const audio = new Audio()
  internal.listen(audio)
  internal.audio = audio
  api.cacheTracks = async () => {}
  api.fillTracks = async () => ({ tracks: [], failed: [] })
  const stream = { kind: 'file', url, quality: 'WAV', via: null, source: null } as const
  let release: (() => void) | null = null
  let reject: (() => void) | null = null
  let hold = false
  api.streamUrl = (ref) => {
    if (!hold || ref !== fixtures[1].ref) return Promise.resolve(stream)
    return new Promise((ok, no) => {
      release = () => ok(stream)
      reject = () => no(new Error('Fixture stream unavailable'))
    })
  }
  player.blendAnalysisOf = (ref) => ({ ref, bpm: ref === fixtures[0].ref ? 100 : 105, bpmConf: 1, gridStable: true }) as
    ReturnType<typeof player.blendAnalysisOf>
  return {
    audio, fixtures, holdB: () => { hold = true },
    releaseB: () => release?.(), rejectB: () => reject?.(),
    fixedTempo: () => player.launchFixedTempo(fixtures[0], [fixtures[1]], 'tempo:rate-fixture', 'Fixture', 1),
  }
}
Object.assign(window, { rateFixture })
