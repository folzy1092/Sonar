<script lang="ts">
  // Карточка строк «как Genius» (PACK_2 §5): превью PNG, формат «Лента / Сторис», «Копировать» и «Сохранить».
  // Рисует lib/lyric-card-draw.ts; короткая ссылка трека — мелко внизу, только если сервер ответил.
  import { fade } from 'svelte/transition'
  import { account } from '../lib/account.svelte'
  import { api, errorText, type Track } from '../lib/api'
  import { lang, t } from '../lib/i18n.svelte'
  import { lyricCardName, lyricCardPng } from '../lib/lyric-card-draw'
  import type { LyricCardFormat } from '../lib/lyric-card-layout'
  import { pop } from '../lib/motion'
  import { offline } from '../lib/offline.svelte'
  import { toBase64 } from '../lib/recap-share'
  import { shortLinkOnly } from '../lib/share'
  import { toast } from '../lib/toast.svelte'

  let { lines, track, onclose }: { lines: string[]; track: Track; onclose: () => void } = $props()

  let format = $state<LyricCardFormat>('feed')
  let link = $state<string | null>(null)
  let png = $state<Promise<Blob> | null>(null)
  let preview = $state<string | null>(null)
  let failed = $state(false)

  // ссылка — один раз на окно; офлайн или без входа — карточка без неё
  $effect(() => {
    if (offline.on) return
    let alive = true
    shortLinkOnly(track, lang(), (body) => account.shareCode(body)).then((url) => {
      if (alive) link = url ? url.replace(/^https?:\/\//, '') : null
    })
    return () => {
      alive = false
    }
  })

  $effect(() => {
    const job = lyricCardPng({
      lines,
      title: track.title,
      artist: track.artist,
      // исходный адрес: /cover в офлайне сам отдаёт обложку с диска, `offline.src` обернул бы её второй раз
      cover: track.cover_url ?? null,
      link,
      format,
    })
    png = job
    failed = false
    let url: string | null = null
    let alive = true
    job.then(
      (blob) => {
        if (!alive) return
        url = URL.createObjectURL(blob)
        preview = url
      },
      () => {
        if (!alive) return
        failed = true
        preview = null
      },
    )
    return () => {
      alive = false
      if (url) URL.revokeObjectURL(url)
    }
  })

  async function copy() {
    if (!png) return
    try {
      if (typeof ClipboardItem === 'undefined' || !navigator.clipboard?.write) throw new Error(t('Буфер обмена недоступен'))
      await navigator.clipboard.write([new ClipboardItem({ 'image/png': png })])
      toast.show(t('Картинка скопирована'))
    } catch (e) {
      toast.show(errorText(e))
    }
  }

  async function save() {
    if (!png) return
    try {
      const saved = await api.saveImage(lyricCardName(track.artist, track.title), t('Сохранить картинкой'), await toBase64(await png))
      if (saved) toast.show(t('Сохранено: {file}', { file: saved }))
    } catch (e) {
      toast.show(errorText(e))
    }
  }

  function onKey(e: KeyboardEvent) {
    if (e.key !== 'Escape') return
    e.stopPropagation()
    onclose()
  }
</script>

<svelte:window onkeydowncapture={onKey} />

<div class="back" transition:fade={{ duration: 200 }} onclick={onclose} role="presentation"></div>
<div class="wrap" role="presentation">
  <div class="card" role="dialog" aria-modal="true" aria-labelledby="lyric-card-title" in:pop={{ y: 10, scale: 0.94, duration: 240 }} out:pop={{ y: 6 }}>
    <h2 id="lyric-card-title">{t('Карточка со строками')}</h2>
    <div class="seg" role="tablist">
      <button role="tab" aria-selected={format === 'feed'} class:on={format === 'feed'} onclick={() => (format = 'feed')}>{t('Лента')}</button>
      <button role="tab" aria-selected={format === 'story'} class:on={format === 'story'} onclick={() => (format = 'story')}>{t('Сторис')}</button>
    </div>
    <div class="shot" class:story={format === 'story'}>
      {#if preview}
        {#key preview}<img src={offline.src(preview)} alt={lines.join(' / ')} in:fade={{ duration: 180 }} />{/key}
      {:else if failed}
        <p class="err">{t('Не получилось нарисовать карточку')}</p>
      {/if}
    </div>
    <div class="actions">
      <button class="btn ghost" onclick={onclose}>{t('Закрыть')}</button>
      <button class="btn ghost" disabled={!preview} onclick={copy}>{t('Копировать')}</button>
      <button class="btn main" disabled={!preview} onclick={save}>{t('Сохранить')}</button>
    </div>
  </div>
</div>

<style>
  .back {
    position: fixed;
    inset: 0;
    z-index: 70;
    background: rgba(0, 0, 0, 0.5);
    backdrop-filter: blur(14px) saturate(1.1);
    -webkit-backdrop-filter: blur(14px) saturate(1.1);
  }
  .wrap {
    position: fixed;
    inset: 0;
    z-index: 71;
    display: grid;
    place-items: center;
    pointer-events: none;
  }
  .card {
    pointer-events: auto;
    display: grid;
    gap: var(--sp-3);
    justify-items: center;
    padding: var(--sp-5);
    border-radius: var(--radius-l);
    background: color-mix(in srgb, var(--surface-2) 94%, transparent);
    border: 1px solid var(--border-strong);
    box-shadow: 0 24px 60px rgba(0, 0, 0, 0.55);
  }
  h2 {
    margin: 0;
    font-size: var(--fs-1);
    font-weight: 700;
    color: var(--text);
  }
  .seg {
    display: inline-flex;
    padding: 3px;
    gap: 2px;
    border-radius: 999px;
    background: var(--plate);
  }
  .seg button {
    height: var(--ctl-s);
    padding: 0 var(--sp-4);
    border-radius: 999px;
    color: var(--text-2);
    font-weight: 600;
    transition:
      background var(--fast) var(--ease),
      color var(--fast) var(--ease);
  }
  .seg button:hover {
    background: var(--hover);
  }
  .seg button.on {
    background: var(--text);
    color: var(--bg, #000);
  }
  /* превью по высоте окна: лента 4:5, сторис 9:16 */
  .shot {
    height: min(62vh, 560px);
    aspect-ratio: 4 / 5;
    display: grid;
    place-items: center;
    border-radius: var(--radius-m);
    overflow: hidden;
    background: var(--ph-wash, var(--plate));
    transition: aspect-ratio 0.32s var(--ease);
  }
  .shot.story {
    aspect-ratio: 9 / 16;
  }
  .shot img {
    grid-area: 1 / 1;
    width: 100%;
    height: 100%;
    object-fit: contain;
  }
  .err {
    margin: 0;
    padding: var(--sp-4);
    color: var(--text-2);
    text-align: center;
  }
  .actions {
    display: flex;
    gap: var(--sp-2);
  }
  .btn {
    height: var(--ctl-m);
    padding: 0 var(--sp-5);
    border-radius: 999px;
    font-weight: 600;
    transition:
      background var(--fast) var(--ease),
      opacity var(--fast) var(--ease),
      transform var(--fast) var(--ease);
  }
  .btn:active:not(:disabled) {
    transform: scale(0.96);
  }
  .btn:disabled {
    opacity: 0.5;
    cursor: default;
  }
  .ghost {
    background: var(--hover);
    color: var(--text);
  }
  .ghost:hover:not(:disabled) {
    background: var(--press);
  }
  .main {
    background: var(--text);
    color: var(--bg, #000);
  }
  @media (prefers-reduced-motion: reduce) {
    .shot {
      transition: none;
    }
  }
</style>
