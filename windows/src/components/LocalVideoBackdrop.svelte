<script lang="ts">
  import { onMount, untrack } from 'svelte'
  import { deviceVideo } from '../lib/local-video/device.svelte'
  import { t } from '../lib/i18n.svelte'
  import { toast } from '../lib/toast.svelte'
  import { syncLocalVideo } from '../lib/local-video/timeline'

  let { trackRef, positionMs, playing, rate, visible }: {
    trackRef: string; positionMs: number; playing: boolean; rate: number; visible: boolean
  } = $props()
  let pageVisible = $state(false), element = $state<HTMLVideoElement | undefined>(), src = $state('')
  let failed = $state(false), frameReady = $state(false), duration = $state(0), showing = $state(false)
  let tint = $state<{ left: string; right: string } | null>(null)
  // Собственный blob-файл уже декодируется в этом video. Два усредненных цвета, без второго декодера/звука.
  $effect(() => {
    const video = element, url = src
    if (!video || !showing || !pageVisible || !url.startsWith('blob:')) { tint = null; return }
    const surface = document.createElement('canvas')
    surface.width = 2; surface.height = 1
    const ctx = surface.getContext('2d', { willReadFrequently: true })
    let timer: ReturnType<typeof setInterval> | undefined
    const sample = () => {
      if (!ctx || video.currentSrc !== url || video.readyState < 2) return
      try {
        ctx.drawImage(video, 0, 0, 2, 1)
        const c = ctx.getImageData(0, 0, 2, 1).data
        tint = { left: `rgba(${c[0]},${c[1]},${c[2]},.32)`, right: `rgba(${c[4]},${c[5]},${c[6]},.32)` }
      } catch { clearInterval(timer); tint = null }
    }
    sample()
    if (playing && !matchMedia('(prefers-reduced-motion: reduce)').matches && !document.documentElement.classList.contains('no-motion'))
      timer = setInterval(sample, 500)
    video.addEventListener('seeked', sample); video.addEventListener('loadeddata', sample)
    return () => { clearInterval(timer); video.removeEventListener('seeked', sample); video.removeEventListener('loadeddata', sample) }
  })
  const entry = $derived(deviceVideo.entry(trackRef))
  const file = $derived(deviceVideo.enabled && visible && pageVisible ? entry.file : undefined)

  onMount(() => {
    const changed = () => { pageVisible = document.visibilityState === 'visible' }
    changed()
    document.addEventListener('visibilitychange', changed)
    return () => document.removeEventListener('visibilitychange', changed)
  })
  $effect(() => {
    const ref = trackRef
    if (deviceVideo.enabled && visible && pageVisible) untrack(() => { void deviceVideo.load(ref) })
  })
  $effect(() => {
    const data = file, ref = trackRef
    frameReady = false; failed = false; duration = 0; showing = false
    if (!data) { src = ''; return }
    // Never pass a path, remote URL, data URI or handle through the DOM or native IPC.
    const url = URL.createObjectURL(data)
    src = url
    return () => {
      const old = untrack(() => element)
      if (old?.getAttribute('src') === url) {
        old.pause(); old.removeAttribute('src'); old.load()
      }
      deviceVideo.clearReport(ref, data)
      URL.revokeObjectURL(url)
    }
  })
  $effect(() => {
    const data = file, ref = trackRef
    if (!data) return
    const state = failed ? 'failed' : !frameReady ? 'loading' : showing ? 'visible' : 'outside'
    untrack(() => deviceVideo.report(ref, data, state))
  })
  function fail() {
    if (failed) return
    failed = true
    showing = false
    toast.show(t('Не удалось открыть видеофайл'))
  }
  $effect(() => {
    const video = element, url = src
    if (!video || !url || failed || !duration) { showing = false; return }
    showing = syncLocalVideo(video, { positionMs, rate, playing, visible: visible && pageVisible,
      duration, currentTime: video.currentTime, offset: entry.offset }, () => {
      // Ignore a play() rejected by an earlier file/hidden view.
      if (element === video && src === url) { fail(); video.pause() }
    })
  })
</script>

<div class="local-video" class:showing={showing && frameReady} aria-hidden="true">
  {#if src && !failed}
    <!-- Decorative muted local background, not the YouTube player; no captions or audible media here. -->
    <!-- svelte-ignore a11y_media_has_caption -->
    <video bind:this={element} {src} muted playsinline disablepictureinpicture preload="auto"
      onloadeddata={() => frameReady = true}
      onloadedmetadata={(event) => duration = event.currentTarget.duration}
      ondurationchange={(event) => duration = event.currentTarget.duration}
      onended={() => showing = false}
      onerror={(event) => { if (event.currentTarget.getAttribute('src') === src) fail() }}></video>
    {#if tint}<div class="edge-light" style:--left={tint.left} style:--right={tint.right}></div>{/if}
  {/if}
</div>

<style>
  .local-video { position: absolute; inset: 0; overflow: hidden; pointer-events: none; opacity: 0; transition: opacity .22s ease-out; }
  .edge-light { position: absolute; inset: 0; pointer-events: none; }
  .edge-light::before, .edge-light::after { content:''; position:absolute; inset:0; transition:background-color .42s ease; }
  .edge-light::before { background-color:var(--left); mask-image:linear-gradient(to right,#000,transparent 36%); }
  .edge-light::after { background-color:var(--right); mask-image:linear-gradient(to left,#000,transparent 36%); }
  @media (prefers-reduced-motion: reduce) { .edge-light::before, .edge-light::after { transition:none; } }
  :global(.no-motion) .edge-light::before, :global(.no-motion) .edge-light::after { transition:none; }
  .local-video.showing { opacity: 1; }
  video { width: 100%; height: 100%; object-fit: cover; filter: brightness(.48); display: block; }
  @media (prefers-reduced-motion: reduce) { .local-video { transition: none; } }
</style>
