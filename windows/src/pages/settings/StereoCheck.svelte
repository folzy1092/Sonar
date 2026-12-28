<script lang="ts">
  import { onDestroy } from 'svelte'
  import { t } from '../../lib/i18n.svelte'
  import { player } from '../../player/player.svelte'
  import { stereoSource } from '../../player/stereo-test'
  import { settingsPanel } from '../settings-section.svelte'
  import { settings } from '../../lib/settings.svelte'
  import { onImportScopeChange } from '../../lib/import-scope'

  let running = $state(false)
  let failed = $state(false)
  let right = $state(false)
  let silent = $state(false)
  let cancel: (() => void) | undefined
  const busy = $derived(player.output.pending || player.playing || player.loading || player.sharedSessionProtected)
  const muted = $derived(silent || !(player.volume > 0))
  const unavailable = $derived(!player.media || !player.previewBus)
  const reason = $derived(busy ? t('Приостанови воспроизведение перед проверкой.')
    : muted ? t('Звук выключен') : unavailable || failed ? t('Не удалось проверить каналы')
    : t('Два тихих сигнала за 2 секунды. Сначала слева, затем справа.'))

  function stop() { cancel?.() }
  onDestroy(onImportScopeChange(stop))
  onDestroy(stop)
  $effect(() => {
    const media = player.media
    const update = () => { silent = !!media && (media.muted || !media.volume); stop() }
    update()
    media?.addEventListener('volumechange', update)
    return () => media?.removeEventListener('volumechange', update)
  })
  $effect(() => {
    void player.output.revision
    settings.get('audio.output_device')
    return stop
  })
  $effect(() => {
    if (!settingsPanel.open || settingsPanel.sub !== 'audio' || busy || muted || unavailable) stop()
  })

  async function toggle() {
    if (cancel) return stop()
    const media = player.media, bus = player.previewBus
    if (!bus || !media || busy || muted || !media.volume || media.muted || document.hidden) return
    const ctx = bus.context as AudioContext
    const abort = new AbortController()
    const { signal } = abort
    let output: ReturnType<typeof stereoSource> | undefined
    let switchAt: ReturnType<typeof setTimeout> | undefined
    const deadline = setTimeout(stop, 3000)
    cancel = () => {
      cancel = undefined
      abort.abort()
      clearTimeout(deadline)
      clearTimeout(switchAt)
      output?.dispose()
      running = false
      right = false
    }
    failed = false
    running = true
    for (const event of ['play','seeking','emptied','volumechange']) media.addEventListener(event, stop, { signal })
    window.addEventListener('pagehide', stop, { signal })
    document.addEventListener('visibilitychange', stop, { signal })
    navigator.mediaDevices?.addEventListener?.('devicechange', stop, { signal })
    try {
      player.holdPreview(signal)
      if (ctx.state === 'suspended') await ctx.resume()
      if (signal.aborted) return
      if (ctx.state !== 'running' || player.previewBus !== bus || player.media !== media || !media.volume || media.muted) return stop()
      output = stereoSource(ctx, Math.min(media.volume, player.volume ** 2), player.testDestination)
      output.source.onended = stop
      ctx.addEventListener('statechange', () => { if (ctx.state !== 'running') stop() }, { signal })
      output.source.start()
      switchAt = setTimeout(() => right = true, 1000)
    } catch {
      if (!signal.aborted) { stop(); failed = true }
    }
  }
</script>

<div class="set-row" data-stereo-test>
  <span class="set-text">
    <b>{t('Проверка стереоканалов')}</b>
    <small id="stereo-hint" role="status">{running ? (right ? t('Правый канал') : t('Левый канал')) : reason}</small>
  </span>
  <div class="set-ctl">
    <button class="btn" aria-describedby="stereo-hint" disabled={!running && (busy || muted || unavailable)} onclick={toggle}>
      {running ? t('Остановить') : t('Проверить')}
    </button>
  </div>
</div>
