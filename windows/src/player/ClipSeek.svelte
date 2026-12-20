<script lang="ts">
  // Ползунок времени, пока источник — видео YouTube (docs/WINDOWS_CLIP_LYRICS_UI.md, «Один источник»): время и
  // длительность — от плеера YouTube, перемотка уходит ему же (seekTo). Как SeekBar: пока тянешь — двигается только
  // ползунок, перемотка — при отпускании. Вид — обычная линия Sonar.
  import { clips } from '../lib/clips/session.svelte'
  import { formatTime, player } from './player.svelte'
  import { t } from '../lib/i18n.svelte'
  import { seekRange } from './seek-range'

  let { onscrub }: { onscrub?: (ms: number | null) => void } = $props()

  let dragging = $state(false)
  let dragMs = $state(0)
  let nowMs = $state(0)
  const duration = $derived(clips.videoDurationMs)
  const shown = $derived(dragging ? dragMs : nowMs)

  const source = () => {
    const v = clips.view
    return clips.driving && v.kind === 'video' && v.ref === player.current?.ref ? v.instance : null
  }
  const position = (ts?: number) => Math.round(clips.videoMs(ts) / 250) * 250
  function preview(ms: number | null) {
    dragging = ms !== null
    if (ms === null) nowMs = position()
    else dragMs = ms
    onscrub?.(ms)
  }

  // часы видео идут плавно между редкими сводками YouTube; кадр — только пока экран открыт
  $effect(() => {
    let raf = 0
    const frame = (ts: number) => {
      raf = requestAnimationFrame(frame)
      if (!dragging) {
        const ms = position(ts)
        if (ms !== nowMs) nowMs = ms
      }
    }
    raf = requestAnimationFrame(frame)
    return () => cancelAnimationFrame(raf)
  })
</script>

<div class="seek">
  <span class="t">{formatTime(shown)}</span>
  <div class="track">
    <input
      type="range"
      min="0"
      max={duration || 1}
      step="250"
      value={shown}
      disabled={!duration}
      aria-label={t('Позиция в клипе')}
      style:--fill="{duration ? Math.min(100, (shown / duration) * 100) : 0}%"
      use:seekRange={{ source: source(), liveSource: source, position, preview, seek: ms => clips.seekVideoMs(ms) }}
    />
  </div>
  <span class="t">{duration ? formatTime(duration) : '–:––'}</span>
</div>

<style>
  .seek {
    display: flex;
    align-items: center;
    gap: 12px;
    width: 100%;
  }
  .t {
    min-width: 38px;
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-3);
    font-variant-numeric: tabular-nums;
  }
  .t:last-child {
    text-align: right;
  }
  .track {
    position: relative;
    flex: 1;
    display: flex;
    align-items: center;
    min-width: 0;
  }
  input {
    flex: 1;
    appearance: none;
    height: 4px;
    margin: 0;
    border-radius: 4px;
    background: linear-gradient(to right, #fff var(--fill), rgba(255, 255, 255, 0.22) var(--fill));
    cursor: pointer;
  }
  input:disabled {
    cursor: default;
  }
  input::-webkit-slider-thumb {
    appearance: none;
    width: 12px;
    height: 12px;
    border-radius: 50%;
    background: #fff;
    opacity: 0;
    transition: opacity var(--fast) var(--ease);
  }
  .seek:hover input:not(:disabled)::-webkit-slider-thumb,
  input:focus-visible::-webkit-slider-thumb {
    opacity: 1;
  }
</style>
