<script lang="ts">
  // Содержимое мини-окна и оверлея (mini.rs): обложка, название, артист, лайк, назад / пауза / вперёд.
  // Тянется мышью за любое место, кроме кнопок; перемотки нет. Двойной клик по обложке — открыть
  // Sonar, крестик — закрыть. Оверлей (Интерфейс → Оверлей) рисуется по виду из главного
  // окна (`overlay:look`): Карточка — та же плашка, Остров — капсула, Полноэкранный — затемнение и большая
  // карточка по центру (клик мимо или Esc — закрыть). Мини-окно тянется мышью по ширине и высоте (mini.rs):
  // содержимое растёт пропорционально (`miniScale`), обложка — квадрат по высоте, текст занимает свободную ширину.
  import { onMount } from 'svelte'
  import { emit, listen } from '@tauri-apps/api/event'
  import { invoke } from '@tauri-apps/api/core'
  import { getCurrentWindow } from '@tauri-apps/api/window'
  import Icon from '../components/Icon.svelte'
  import PlayPause from '../components/PlayPause.svelte'
  import type { MiniCmd, MiniState } from '../lib/mini.svelte'
  import type { OverlayLook } from '../lib/overlay'
  import { settings } from '../lib/settings.svelte'
  import { t } from '../lib/i18n.svelte'
  import { offline } from '../lib/offline.svelte'
  import { miniScale, miniTall } from '../lib/mini-fit'

  let { kind = 'mini' }: { kind?: 'mini' | 'overlay' } = $props()

  /** Мини-окно — всегда карточка, непрозрачность как раньше. */
  const MINI_LOOK: OverlayLook = { mode: 'card', shape: 'rounded', opacity: 94, scale: 100 }

  let s = $state<MiniState>({ title: null, artist: null, cover_url: null, playing: false, liked: false, has: false, next: null })
  // mini.rs создаёт каждое новое окно закреплённым. Меняем индикатор только после ответа ОС.
  let pinned = $state(true)
  let pinPending = $state(false)
  let pinFailed = $state(false)
  async function togglePin() {
    if (pinPending || kind !== 'mini') return
    pinPending = true
    pinFailed = false
    try {
      await getCurrentWindow().setAlwaysOnTop(!pinned)
      pinned = !pinned
    } catch {
      pinFailed = true
    } finally {
      pinPending = false
    }
  }

  let look = $state<OverlayLook | null>(null)
  const shown = $derived(kind === 'mini' ? MINI_LOOK : (look ?? MINI_LOOK))
  // размер окна: мини-окно подгоняет вёрстку под него, оверлей задаётся настройками
  let winW = $state(window.innerWidth)
  let winH = $state(window.innerHeight)
  const fit = $derived(kind === 'mini')
  const zoom = $derived(fit ? miniScale(winW, winH) : shown.scale / 100)
  const tall = $derived(fit && miniTall(winH, zoom))
  const overlayTall = $derived(kind === 'overlay' && winH / zoom >= 43)

  const cmd = (c: MiniCmd) => void emit('mini:cmd', c)

  onMount(() => {
    // отдельное окно — свой флаг офлайна: обложки в офлайне только из кэша
    offline.init()
    // язык интерфейса — из настроек (t() читает general.language); вид оверлея — пока не пришёл свой
    void settings.load().then(() => {
      if (kind === 'overlay' && !look) {
        const g = settings.get.bind(settings)
        look = { mode: g('overlay.mode'), shape: g('overlay.shape'), opacity: g('overlay.opacity'), scale: g('overlay.scale') }
      }
    })
    let got = false
    const off = listen<MiniState>('mini:state', (e) => {
      got = true
      s = e.payload
    })
    const offLook = kind === 'overlay' ? listen<OverlayLook>('overlay:look', (e) => (look = e.payload)) : null
    void emit(`${kind}:hello`)
    // главное окно могло не успеть ответить — спрашиваем, пока не придёт состояние
    const retry = setInterval(() => (got ? clearInterval(retry) : void emit(`${kind}:hello`)), 1000)
    const bye = () => void emit(`${kind}:bye`)
    const esc = (e: KeyboardEvent) => e.key === 'Escape' && shown.mode === 'fullscreen' && close()
    window.addEventListener('beforeunload', bye)
    window.addEventListener('keydown', esc)
    return () => {
      void off.then((f) => f())
      void offLook?.then((f) => f())
      clearInterval(retry)
      window.removeEventListener('beforeunload', bye)
      window.removeEventListener('keydown', esc)
    }
  })

  /** Растягивание мини-окна за уголок. */
  function resize(e: PointerEvent) {
    if (e.button !== 0) return
    e.preventDefault()
    void getCurrentWindow().startResizeDragging('SouthEast').catch(() => {})
  }

  /** Закрыть плашку. Мини-окно возвращает Sonar на экран, оверлей — просто уходит. */
  function close() {
    void emit(`${kind}:bye`)
    // закрывает Rust (destroy); не вышло — закрываемся сами. После успеха самим не надо: destroy ищет окно по
    // имени и мог бы закрыть уже новый оверлей, открытый автопоказом между вызовами
    const command = kind === 'mini' ? 'mini_window' : 'overlay_window'
    void invoke(command, { show: false }).catch(() => getCurrentWindow().destroy())
  }
</script>

{#snippet art(size: number | null)}
  <button class="art" style:--size={size == null ? null : `${size}px`} title={t('Открыть Sonar (двойной клик)')} ondblclick={() => invoke('show_main')}>
    {#key s.cover_url}
      {#if s.cover_url}<img src={offline.src(s.cover_url)} alt="" draggable="false" />{:else}<span class="ph"><Icon name="music" size={(size ?? 44) * 0.4} /></span>{/if}
    {/key}
  </button>
{/snippet}

{#snippet controls(big: boolean, like: boolean)}
  {@const k = big ? 1.5 : 1}
  <div class="ctl" class:big>
    {#if like}
      <button class="ic like" class:on={s.liked} disabled={!s.has} aria-label={s.liked ? t('Убрать из Любимых') : t('В Любимые')} onclick={() => cmd('like')}>
        <Icon name="heart" size={16 * k} filled={s.liked} />
      </button>
      <button class="ic" disabled={!s.has} aria-label={t('Назад')} onclick={() => cmd('prev')}><Icon name="prev" size={17 * k} filled /></button>
    {/if}
    <button class="play" disabled={!s.has} aria-label={s.playing ? t('Пауза') : t('Играть')} onclick={() => cmd('toggle')}>
      <PlayPause playing={s.playing} size={17 * k} />
    </button>
    <button class="ic" disabled={!s.has} aria-label={t('Вперёд')} onclick={() => cmd('next')}><Icon name="next" size={17 * k} filled /></button>
  </div>
{/snippet}

<svelte:window bind:innerWidth={winW} bind:innerHeight={winH} />

{#if shown.mode === 'fullscreen'}
  <!-- клик мимо карточки закрывает; с клавиатуры — Esc -->
  <div class="full" role="presentation" style:--a={shown.opacity} onclick={(e) => e.target === e.currentTarget && close()}>
    <div class="stage" class:square={shown.shape === 'square'} style:zoom>
      {@render art(220)}
      {#key s.title}
        <div class="big-meta">
          <b>{s.title ?? t('Ничего не играет')}</b>
          <small>{s.artist ?? 'Sonar'}</small>
        </div>
      {/key}
      {@render controls(true, true)}
    </div>
    <small class="esc">{t('Закрыть: Esc или клик мимо')}</small>
  </div>
{:else}
  {@const island = shown.mode === 'island'}
  <div
    class="mini"
    class:island
    class:overlay={kind === 'overlay'}
    class:square={shown.shape === 'square'}
    class:fit
    class:tall
    style:--a={shown.opacity}
    style:--k={zoom}
    style:zoom
    data-tauri-drag-region
  >
    {@render art(fit ? null : Math.max(20, Math.min(island ? 32 : 46, winH / zoom - 12)))}
    <div class="meta" data-tauri-drag-region>
      {#key s.title}
        <b data-tauri-drag-region title={s.title ?? undefined}>{s.title ?? t('Ничего не играет')}</b>
        {#if !island || overlayTall}<small title={s.artist ?? undefined} data-tauri-drag-region>{s.artist ?? 'Sonar'}</small>{/if}
      {/key}
      {#if fit && (s.next || pinFailed)}
        {@const line = pinFailed ? t('Не удалось изменить закрепление окна') : t('Далее · {track}', { track: s.next ?? '' })}
        <small class="following" class:failed={pinFailed} title={line} data-tauri-drag-region>{line}</small>
      {/if}
    </div>
    {@render controls(false, !island)}
    {#if fit}
      <div class="window-actions">
        <button class="ic" aria-label={t('Закрыть мини-плеер')} title={t('Закрыть')} onclick={close}><Icon name="x" size={13} /></button>
        <button class="ic" class:on={pinned} disabled={pinPending} aria-pressed={pinned}
          aria-label={t('Поверх других окон')} title={t('Поверх других окон')} onclick={togglePin}>
          <Icon name="pin" size={15} filled={pinned} />
        </button>
      </div>
    {:else}
      <button class="x" aria-label={t('Закрыть оверлей')} title={t('Закрыть')} onclick={close}><Icon name="x" size={11} /></button>
    {/if}
    {#if fit}
      <!-- уголок для растягивания: края окна тоже тянутся, но они тонкие -->
      <button class="grip" tabindex="-1" aria-label={t('Изменить размер')} title={t('Изменить размер')} onpointerdown={resize}></button>
    {/if}
  </div>
{/if}

<style>
  :global(html.mini-window),
  :global(html.mini-window body) {
    background: transparent;
  }
  .mini {
    position: relative;
    display: flex;
    align-items: center;
    gap: 10px;
    /* zoom растягивает и vh — делим, чтобы плашка ровно заняла окно */
    height: calc(100vh / var(--k, 1));
    padding: 0 10px 0 8px;
    border-radius: 14px;
    background: color-mix(in srgb, var(--surface-1) calc(var(--a, 94) * 1%), transparent);
    border: 1px solid var(--border-strong);
    overflow: hidden;
    cursor: grab;
    animation: in 0.28s var(--ease);
  }
  @keyframes in {
    from {
      opacity: 0;
      scale: 0.96;
    }
  }
  .mini.square {
    border-radius: 4px;
  }
  /* Мини-окно с растягиванием: обложка — квадрат по высоте плашки, название и артист — на всю свободную ширину */
  .mini.fit {
    gap: 5px;
    padding-right: 7px;
    --size: min(calc(100vh / var(--k, 1) - 20px), calc(100vw / var(--k, 1) - 285px));
  }
  .window-actions {
    display: grid;
    flex: none;
  }
  .window-actions .ic { width: 25px; height: 25px; }
  .window-actions .on { color: var(--accent); }
  .mini.fit .meta { grid-template-columns: minmax(0, 1fr); line-height: 1.2; }
  .mini.fit .following { color: var(--text-2); font-size: calc(11px * var(--fs, 1)); }
  .mini.fit .failed { color: var(--danger); }
  .mini.fit.tall .meta b {
    display: -webkit-box;
    -webkit-box-orient: vertical;
    -webkit-line-clamp: 2;
    line-clamp: 2;
    white-space: normal;
    overflow-wrap: anywhere;
  }
  /* уголок растягивания: виден при наведении */
  .grip {
    position: absolute;
    right: 0;
    bottom: 0;
    width: 16px;
    height: 16px;
    cursor: nwse-resize;
    opacity: 0;
    background: linear-gradient(135deg, transparent 55%, var(--text-3) 55% 62%, transparent 62% 76%, var(--text-3) 76% 83%, transparent 83%);
    transition: opacity var(--fast) var(--ease);
  }
  .mini:hover .grip {
    opacity: 0.7;
  }
  /* Остров — капсула: обложка-кружок, название и две кнопки */
  .mini.island {
    gap: 7px;
    padding: 0 8px 0 6px;
    border-radius: 999px;
    background: color-mix(in srgb, #000 calc(var(--a, 94) * 1%), transparent);
    color: #fff;
    --text: #fff;
    --text-2: rgb(255 255 255 / 0.75);
    --text-3: rgb(255 255 255 / 0.55);
    --on-text: #000;
  }
  .mini.island.square {
    border-radius: 8px;
  }
  .mini.island .art {
    border-radius: 50%;
  }
  .mini.overlay {
    gap: 8px;
    padding: 0 8px;
    /* The window overlays other apps by design; keep text readable through the selected opacity. */
    background: color-mix(in srgb, var(--surface-1) calc(var(--a, 94) * 1%), transparent);
  }
  .mini.overlay.island {
    background: color-mix(in srgb, #000 calc(var(--a, 94) * 1%), transparent);
    gap: 6px;
  }
  .mini.island .meta b {
    font-size: calc(13px * var(--fs, 1));
    font-weight: 600;
  }
  .mini.island .play {
    width: 28px;
    height: 28px;
  }
  .art {
    flex: none;
    width: var(--size, 44px);
    height: var(--size, 44px);
    border-radius: 9px;
    overflow: hidden;
    cursor: pointer;
  }
  .art img,
  .ph {
    display: grid;
    place-items: center;
    width: 100%;
    height: 100%;
    object-fit: cover;
    background: var(--surface-3);
    color: var(--text-3);
    animation: in 0.3s var(--ease);
  }
  .meta {
    flex: 1;
    min-width: 0;
    display: grid;
  }
  .meta b,
  .meta small {
    overflow: hidden;
    white-space: nowrap;
    text-overflow: ellipsis;
    animation: in 0.3s var(--ease);
  }
  .meta b {
    font-size: calc(14px * var(--fs, 1));
    font-weight: 700;
  }
  .meta small {
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-3);
  }
  .ctl {
    display: flex;
    align-items: center;
    gap: 2px;
  }
  .ic {
    display: grid;
    place-items: center;
    width: 28px;
    height: 28px;
    border-radius: 8px;
    color: var(--text-2);
    transition:
      color var(--fast) var(--ease),
      transform var(--fast) var(--ease);
  }
  .ic:hover:not(:disabled) {
    color: var(--text);
  }
  .ic:active:not(:disabled),
  .play:active:not(:disabled) {
    transform: scale(0.9);
  }
  .like.on {
    color: var(--accent);
  }
  .play {
    display: grid;
    place-items: center;
    width: 34px;
    height: 34px;
    margin: 0 2px;
    border-radius: 50%;
    background: var(--text);
    color: var(--on-text);
    transition: transform var(--fast) var(--ease);
  }
  button:disabled {
    opacity: 0.4;
    cursor: default;
  }
  .x {
    position: absolute;
    top: 3px;
    right: 3px;
    display: grid;
    place-items: center;
    width: 16px;
    height: 16px;
    border-radius: 50%;
    background: var(--surface-3);
    color: var(--text-2);
    opacity: 0;
    transition: opacity var(--fast) var(--ease);
  }
  .mini:hover .x,
  .mini:focus-within .x {
    opacity: 1;
  }
  .mini.overlay .x {
    position: static;
    flex: none;
    width: 20px;
    height: 24px;
    border-radius: 6px;
    background: transparent;
    translate: none;
    opacity: .65;
  }
  .mini.overlay .x:hover,
  .mini.overlay .x:focus-visible {
    opacity: 1;
    color: var(--text);
  }
  .mini.overlay .ctl {
    flex: none;
    gap: 0;
  }
  .mini.overlay .ic {
    width: 26px;
  }
  .mini.overlay.island .meta small {
    font-size: calc(10px * var(--fs, 1));
  }
  /* Полноэкранный: затемнение на весь экран и большая карточка по центру */
  .full {
    position: fixed;
    inset: 0;
    display: grid;
    place-items: center;
    background: color-mix(in srgb, #000 calc(var(--a, 90) * 0.6%), transparent);
    animation: fade 0.3s var(--ease);
  }
  @keyframes fade {
    from {
      opacity: 0;
    }
  }
  .stage {
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: 18px;
    width: 300px;
    padding: 28px 26px 24px;
    border-radius: 24px;
    background: color-mix(in srgb, var(--surface-1) calc(var(--a, 90) * 1%), transparent);
    border: 1px solid var(--border-strong);
    box-shadow: 0 30px 80px rgb(0 0 0 / 0.45);
    animation: rise 0.42s var(--ease);
  }
  .stage.square {
    border-radius: 6px;
  }
  .stage.square .art {
    border-radius: 3px;
  }
  .stage .art {
    border-radius: 16px;
    box-shadow: 0 12px 40px rgb(0 0 0 / 0.35);
  }
  @keyframes rise {
    from {
      opacity: 0;
      translate: 0 16px;
      scale: 0.94;
    }
  }
  .big-meta {
    display: grid;
    gap: 3px;
    width: 100%;
    text-align: center;
    animation: in 0.3s var(--ease);
  }
  .big-meta b,
  .big-meta small {
    overflow: hidden;
    white-space: nowrap;
    text-overflow: ellipsis;
  }
  .big-meta b {
    font-size: calc(19px * var(--fs, 1));
    font-weight: 700;
  }
  .big-meta small {
    font-size: calc(14px * var(--fs, 1));
    color: var(--text-3);
  }
  .ctl.big {
    gap: 10px;
  }
  .ctl.big .ic {
    width: 42px;
    height: 42px;
    border-radius: 12px;
  }
  .ctl.big .play {
    width: 56px;
    height: 56px;
  }
  .esc {
    position: fixed;
    bottom: 28px;
    left: 0;
    right: 0;
    text-align: center;
    font-size: calc(12px * var(--fs, 1));
    color: rgb(255 255 255 / 0.6);
    pointer-events: none;
  }
  @media (prefers-reduced-motion: reduce) {
    .stage {
      animation: fade 0.3s var(--ease);
    }
  }
</style>
