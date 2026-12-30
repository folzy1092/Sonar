import { connectVolume, applyOutputVolume } from '../../src/player/output-volume'
import { mountStream } from '../../src/player/mount-stream'
import { releaseMse } from '../../src/player/mse/mse-stream'
import { OUTPUT_WORKLET } from '../../src/player/mac-output'
import { eq, EQ_FREQS } from '../../src/player/eq.svelte'
import { Effects } from '../../src/player/effects'
import { Leveler } from '../../src/player/leveler'
import { awaitLevelerConvergence } from './leveler-fixture'
import { HeadphoneStage } from '../../src/player/headphones'
import { scheduleBlendTick } from '../../src/player/blend/tick'
import { DeckChain } from '../../src/player/blend/deck-chain'
import { addLowCorrection } from '../../src/player/blend/low-mix'
import { syncSpeedFlags } from '../../src/player/rate-glide'

const bridge = window as Window & { webkit: { messageHandlers: { check: { postMessage: (s: string) => void } } } }
const log = (message: string) => bridge.webkit.messageHandlers.check.postMessage(message)
const wait = (ms: number) => new Promise<void>(done => setTimeout(done, ms))
function check(condition: boolean, name: string) {
  if (!condition) throw Error(name)
}

// Генератор в Web Audio не обнаружит потерю громкости у HLS. Меняем источник
// настоящего <audio> на том же деке. MP3 состоит только из кадров тишины.
async function checkStreams(ctx: AudioContext, silent: GainNode) {
  const audio = new Audio()
  audio.crossOrigin = 'anonymous'
  const master = connectVolume(ctx.createMediaElementSource(audio), silent, navigator.platform)!
  const frames = new Uint8Array(160 * 417)
  for (let offset = 0; offset < frames.length; offset += 417) frames.set([0xff, 0xfb, 0x90, 0], offset)
  const track = URL.createObjectURL(new Blob([frames], { type: 'audio/mpeg' }))
  const manifest = '#EXTM3U\n#EXT-X-TARGETDURATION:5\n#EXT-X-VERSION:3\n#EXTINF:4.18,\n' + track + '\n#EXT-X-ENDLIST\n'
  const list = URL.createObjectURL(new Blob([manifest], { type: 'application/vnd.apple.mpegurl' }))
  try {
    for (const mode of ['hls', 'file', 'mse', 'file']) {
      const hls = mode === 'hls'
      applyOutputVolume(master, [audio], 0.22 ** 2)
      const handle = await mountStream(audio, {
        kind: hls ? 'hls' : 'file', url: hls ? list : track, quality: 'MP3', via: null, source: null,
      }, 0, mode === 'mse')
      try {
        check(!hls || !!handle, 'hls.js')
        const direct = hls || audio.src !== track
        const matches = (v: number) => Math.abs(audio.volume - (direct ? v ** 2 : 1)) < 1e-6
        check(matches(0.22), mode + ' before play')
        await audio.play()
        // WKWebView может разрешить play() до первого декодированного кадра.
        for (let n = 0; n < 80 && audio.currentTime === 0 && !audio.error; n++) await wait(50)
        log(mode + ' start ' + JSON.stringify({ time: audio.currentTime, ready: audio.readyState, paused: audio.paused, error: audio.error?.message, state: ctx.state }))
        for (const level of [1, 0.5, 0, 0.8, 1]) {
          applyOutputVolume(master, [audio], level ** 2)
          await wait(80)
          check(matches(level), mode + ' volume ' + level)
        }
        check(audio.currentTime > 0, mode + ' playback')
        log(mode + ' volume PASS, direct ' + direct)
      } finally {
        audio.pause()
        handle?.destroy()
        releaseMse(audio)
        audio.removeAttribute('src')
        audio.load()
      }
    }
  } finally {
    URL.revokeObjectURL(list)
    URL.revokeObjectURL(track)
  }
}

async function run() {
  log([location.origin, devicePixelRatio, isSecureContext, typeof AudioWorkletNode, typeof crypto.randomUUID].join(' '))
  check(isSecureContext && location.origin === 'tauri://localhost', 'origin')
  const ctx = new AudioContext()
  const meter = ctx.createAnalyser(), silent = ctx.createGain()
  silent.gain.value = 0
  meter.connect(silent).connect(ctx.destination)
  const a = new DeckChain(ctx), b = new DeckChain(ctx)
  const mix = ctx.createGain(), phones = new HeadphoneStage(ctx)
  const normal = new Leveler(ctx), effects = new Effects(ctx)
  a.output.connect(mix)
  b.output.connect(mix)
  b.gain.gain.value = 0
  mix.connect(phones.input)
  eq.connect(ctx, phones.output, normal.input)
  normal.node.connect(effects.input)
  const volume = connectVolume(effects.output, meter, navigator.platform)!
  await ctx.resume()
  await addLowCorrection(ctx, a.output, b.output, mix)
  const work = URL.createObjectURL(new Blob([OUTPUT_WORKLET], {type:'application/javascript'}))
  await ctx.audioWorklet.addModule(work)
  URL.revokeObjectURL(work)
  const sink = new AudioWorkletNode(ctx, 'sonar-output', {outputChannelCount:[2]})
  let packets = 0
  sink.port.onmessage = ({ data }) => {
    if (data.byteLength === 8196 && new Float32Array(data).some(n => Math.abs(n) > .001)) packets++
  }
  volume.connect(sink).connect(silent)
  const wave = ctx.createOscillator(), other = ctx.createOscillator()
  wave.frequency.value = 1000
  other.frequency.value = 500
  wave.connect(a.gain)
  other.connect(b.gain)
  wave.start()
  other.start()
  const data = new Float32Array(meter.fftSize)
  const rms = () => {
    meter.getFloatTimeDomainData(data)
    return Math.sqrt(data.reduce((sum, n) => sum + n*n, 0) / data.length)
  }
  const levels = []
  for (const v of [1, .5, 0, .8, 1]) {
    applyOutputVolume(volume, [], v*v)
    await wait(160)
    levels.push(rms())
  }
  log('RMS ' + levels.join(' ') + ', packets ' + packets)
  check(levels[0] > .1 && packets > 0 && levels.every((v,i) => Math.abs(v / levels[0] - [1,.25,0,.64,1][i]) < .035), 'volume')
  eq.setBand(EQ_FREQS.indexOf(1000), -12)
  await wait(300)
  const cut = rms()/levels[0]
  log('EQ ' + cut)
  check(cut < .4 && cut > .15, 'EQ')
  eq.set(EQ_FREQS.map(() => 0))
  phones.apply({ id:'test', name:'test', source:'local', preamp_db: -6, filters: [{type:'PK',fc:1000,q:1,gain_db:-6}] }, true)
  await wait(300)
  check(rms() / levels[0] < .35, 'AutoEq')
  phones.apply(null, false)
  normal.setEnabled(true)
  // A background WKWebView can advance audio time more slowly than wall time.
  // Check real nonzero convergence, never a single early sample (or silence).
  log(await awaitLevelerConvergence({
    wallNow: () => performance.now(), audioNow: () => ctx.currentTime, state: () => ctx.state,
    ratio: () => rms() / levels[0], gain: () => normal.node.gain.value, wait,
  }))
  normal.setEnabled(false)
  await a.setUserPitch(1.5)
  await wait(350)
  meter.getFloatTimeDomainData(data)
  const hz = data.reduce((n,v,i) => n + Number(i && v >= 0 && data[i-1] < 0), 0) * ctx.sampleRate / data.length
  log('pitch ' + hz)
  check(hz > 1300 && hz < 1700, 'pitch')
  await a.setUserPitch(1)
  effects.setReverb(.4)
  effects.setSpace(8)
  // Модуль пространства загружается асинхронно. Отсчёт для замера начинается
  // после подключения worklet, включая случай параллельной сборки на CI.
  const spaceStart = performance.now()
  while (!effects.usingSpace && performance.now() - spaceStart < 5000) await wait(30)
  await wait(400)
  log('space ' + effects.usingSpace + ', reverb ' + effects.usingReverb + ', rms ' + rms())
  check(effects.usingSpace && effects.usingReverb && rms() > .01, 'space/reverb')
  const end = ctx.currentTime + .5
  a.gain.gain.setValueAtTime(1, ctx.currentTime).linearRampToValueAtTime(0, end)
  b.gain.gain.setValueAtTime(0, ctx.currentTime).linearRampToValueAtTime(1, end)
  for (let i=0; i<9; i++) {
    await wait(80)
    check(rms() > .01, 'crossfade ' + i)
  }
  const el = new Audio()
  syncSpeedFlags(el, false, 1.25)
  check(!el.preservesPitch && el.defaultPlaybackRate === 1.25, 'speed')
  log('crossfade PASS, suspend at ' + ctx.currentTime)
  const before = packets
  await ctx.suspend()
  log('suspended ' + ctx.state)
  await wait(160)
  await ctx.resume()
  log('resumed ' + ctx.state)
  await wait(250)
  check(rms() > .01 && packets > before, 'resume')
  const started = ctx.currentTime
  for (let i = 0; i < 16; i++) await new Promise<void>(done => scheduleBlendTick(done, 50, ctx))
  const elapsed = ctx.currentTime - started
  check(elapsed > .65 && elapsed < 3, 'blend timer ' + elapsed)
  log('blend timer PASS, 16 × 50 ms in ' + elapsed)
  wave.stop()
  other.stop()
  await checkStreams(ctx, silent)
  await ctx.close()
}
run().then(() => log('PASS'), e => log('FAIL ' + String(e) + ' ' + e.stack))
