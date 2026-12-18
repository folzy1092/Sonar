<script lang="ts">
  import { onMount, untrack } from 'svelte'
  import { deviceVideo } from '../lib/local-video/device.svelte'
  import { syncLocalVideo } from '../lib/local-video/timeline'

  let { trackRef, positionMs, playing, rate, visible }: {
    trackRef: string; positionMs: number; playing: boolean; rate: number; visible: boolean
  } = $props()
  let pageVisible = $state(false), element = $state<HTMLVideoElement | undefined>(), src = $state('')
  let failed = $state(false), duration = $state(0), showing = $state(false)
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
    const data = file
    failed = false; duration = 0; showing = false
    if (!data) { src = ''; return }
    // Never pass a path, remote URL, data URI or handle through the DOM or native IPC.
    const url = URL.createObjectURL(data)
    src = url
    return () => {
      const old = untrack(() => element)
      if (old?.getAttribute('src') === url) {
        old.pause(); old.removeAttribute('src'); old.load()
      }
      URL.revokeObjectURL(url)
    }
  })
  $effect(() => {
    const video = element, url = src
    if (!video || !url || failed || !duration) { showing = false; return }
    showing = syncLocalVideo(video, { positionMs, rate, playing, visible: visible && pageVisible,
      duration, currentTime: video.currentTime, offset: entry.offset }, () => {
      // Ignore a play() rejected by an earlier file/hidden view.
      if (element === video && src === url) { failed = true; video.pause() }
    })
  })
</script>

<div class="local-video" class:showing aria-hidden="true">
  {#if src && !failed}
    <!-- Decorative muted local background, not the YouTube player; no captions or audible media here. -->
    <!-- svelte-ignore a11y_media_has_caption -->
    <video bind:this={element} {src} muted playsinline disablepictureinpicture preload="metadata"
      onloadedmetadata={(event) => duration = event.currentTarget.duration}
      ondurationchange={(event) => duration = event.currentTarget.duration}
      onended={() => showing = false}
      onerror={(event) => { if (event.currentTarget.getAttribute('src') === src) { failed = true; showing = false } }}></video>
  {/if}
</div>

<style>
  .local-video { position: absolute; inset: 0; overflow: hidden; pointer-events: none; opacity: 0; transition: opacity .22s ease-out; }
  .local-video.showing { opacity: 1; }
  video { width: 100%; height: 100%; object-fit: cover; filter: brightness(.48); display: block; }
  @media (prefers-reduced-motion: reduce) { .local-video { transition: none; } }
</style>
