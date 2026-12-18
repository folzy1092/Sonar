<script lang="ts">
  // Подсказки первого запуска (docs/ONBOARDING.md, шаг 3, Э3): поверх настоящего интерфейса затемнение с вырезом
  // вокруг нужного элемента, рядом карточка «заголовок · текст · Дальше / Пропустить». Порядок и пропуск
  // невидимых — `nextTip` из `lib/onboarding-core.ts` (через стор); где стоит карточка — `lib/tip-position.ts`;
  // какой элемент подсвечивать — `data-onboard-tip` (`lib/tip-anchor.ts`). Старому аккаунту сначала — плашка
  // «Показать, что где?». Подсказки ждут, пока открыто что-то модальное (настройки, Ctrl+K, подтверждение, большой
  // плеер, меню): поверх них не лезут. Esc — пропустить всё, Enter / → — дальше, клик по затемнению ничего не делает.
  // «Меньше движения»: вырез и карточка не переезжают, а появляются на новом месте прозрачностью.
  import { untrack } from 'svelte'
  import { confirm } from '../../lib/confirm.svelte'
  import { t } from '../../lib/i18n.svelte'
  import { pop, reducedMotion, xfade } from '../../lib/motion'
  import { ONBOARDING_TIPS, TIP_IDS, type TipId } from '../../lib/onboarding-core'
  import { onboarding } from '../../lib/onboarding.svelte'
  import { quick } from '../../lib/quick.svelte'
  import { findAnchor } from '../../lib/tip-anchor'
  import { placeTip, type Size, type TipPlacement } from '../../lib/tip-position'
  import { lyrics } from '../../lyrics/lyrics.svelte'
  import { settingsPanel } from '../../pages/settings-section.svelte'
  import WindowControls from '../WindowControls.svelte'

  /** Как часто сверяем экран: окно двигают, панели выезжают, страницы меняются. */
  const POLL_MS = 250
  /** Нечего показывать (все элементы вне экрана) дольше этого — подсказки считаются пройденными. */
  const NONE_GRACE_MS = 1500
  /** Размер карточки до первого замера. */
  const GUESS: Size = { width: 320, height: 170 }
  /** Окна поверх интерфейса: подтверждение, меню, диалоги. */
  const MODAL = '[role="alertdialog"], [aria-modal="true"], [role="menu"]'

  let layerEl: HTMLElement | undefined = $state()
  let cardEl: HTMLElement | undefined = $state()
  let nextBtn: HTMLButtonElement | undefined = $state()
  let skipBtn: HTMLButtonElement | undefined = $state()

  let current = $state<TipId | null>(null)
  let placement = $state<TipPlacement | null>(null)
  let position = $state({ n: 1, total: 1, last: true })
  let blocked = $state(false)
  let calm = $state(false)
  let emptySince: number | null = null

  const tip = $derived(ONBOARDING_TIPS.find((x) => x.id === current) ?? null)
  const shown = $derived(onboarding.tipsOn && !blocked && tip !== null && placement !== null)
  const offered = $derived(onboarding.offerOn && !blocked)

  const visible = (id: TipId) => findAnchor(id) !== null

  /** Что-то модальное уже открыто — подсказки ждут. */
  function modalOpen(): boolean {
    if (settingsPanel.open || lyrics.fullscreen || quick.open || confirm.current !== null || onboarding.screen !== null) return true
    return [...document.querySelectorAll(MODAL)].some((el) => !layerEl?.contains(el))
  }

  /** Подсказка сейчас — первая не показанная с видимым элементом; пока её элемент на месте, не прыгаем к другой. */
  function choose(): TipId | null {
    if (current && !onboarding.seenTips.includes(current) && visible(current)) return current
    return onboarding.pickTip(visible)
  }

  function recompute() {
    // окно свёрнуто или спрятано в трей: якорей «нет» не из-за интерфейса — тик пропускаем и время без якорей не копим
    if (document.hidden) {
      emptySince = null
      return
    }
    blocked = modalOpen()
    if (blocked || !onboarding.tipsOn) {
      emptySince = null
      return
    }
    const id = choose()
    const anchor = id ? findAnchor(id) : null
    if (!id || !anchor) {
      placement = null
      emptySince ??= Date.now()
      if (Date.now() - emptySince > NONE_GRACE_MS) onboarding.finish()
      return
    }
    emptySince = null
    calm = reducedMotion()
    const seen = onboarding.seenTips
    const rest = TIP_IDS.filter((x) => !seen.includes(x) && visible(x)).length
    const spot = { n: seen.length + 1, total: seen.length + rest, last: rest <= 1 }
    if (spot.n !== position.n || spot.total !== position.total || spot.last !== position.last) position = spot
    const size = cardEl ? { width: cardEl.offsetWidth, height: cardEl.offsetHeight } : GUESS
    const next = placeTip(anchor.rect, size, { width: window.innerWidth, height: window.innerHeight })
    current = id
    if (!placement || placement.side !== next.side || placement.left !== next.left || placement.top !== next.top || placement.hole.left !== next.hole.left || placement.hole.top !== next.hole.top || placement.hole.width !== next.hole.width || placement.hole.height !== next.hole.height) {
      placement = next
    }
  }

  function advance() {
    if (!current) return
    onboarding.advanceTip(current, visible)
    recompute()
  }

  // таймер и подписки живут, только пока есть что показывать
  $effect(() => {
    if (!onboarding.tipsOn && !onboarding.offerOn) return
    untrack(() => {
      current = null
      placement = null
      emptySince = null
      recompute()
    })
    const timer = setInterval(recompute, POLL_MS)
    window.addEventListener('resize', recompute)
    window.addEventListener('scroll', recompute, true)
    return () => {
      clearInterval(timer)
      window.removeEventListener('resize', recompute)
      window.removeEventListener('scroll', recompute, true)
    }
  })

  // сменился текст (другая подсказка) — карточка могла стать выше или ниже: замерить и поставить заново
  $effect(() => {
    void current
    void tip
    untrack(() => void Promise.resolve().then(recompute))
  })

  // фокус на «Дальше», пока подсказка на экране
  $effect(() => {
    if (shown) nextBtn?.focus({ preventScroll: true })
  })

  function onKey(e: KeyboardEvent) {
    if (e.isComposing) return
    if (e.key === 'Escape') {
      e.preventDefault()
      e.stopPropagation()
      onboarding.finish()
    } else if (e.key === 'Enter' && (document.activeElement === nextBtn || document.activeElement === skipBtn)) {
      // фокус на кнопке — пусть жмётся она (клик сработает сам), горячие клавиши плеера за затемнением не слышат
      e.stopPropagation()
    } else if (e.key === 'Enter' || e.key === 'ArrowRight') {
      e.preventDefault()
      e.stopPropagation()
      if (!e.repeat) advance()
    } else if (e.key === 'Tab') {
      // фокус ходит только между двумя кнопками карточки
      e.preventDefault()
      ;(document.activeElement === nextBtn ? skipBtn : nextBtn)?.focus()
    } else if (!e.ctrlKey && !e.altKey && !e.metaKey && e.code !== 'Space') {
      // одиночные клавиши не должны срабатывать горячими клавишами плеера за затемнением
      e.stopPropagation()
    }
  }

  $effect(() => {
    if (!shown) return
    window.addEventListener('keydown', onKey, true)
    return () => window.removeEventListener('keydown', onKey, true)
  })

  /** Клик по затемнению ничего не делает, но фокус с кнопки не уводит. */
  const keepFocus = (e: MouseEvent) => e.preventDefault()
</script>

{#if shown && tip && placement}
  <div
    class="tips"
    class:calm
    bind:this={layerEl}
    role="dialog"
    aria-modal="true"
    aria-labelledby="tip-title"
    aria-describedby="tip-text"
    tabindex="-1"
    onmousedown={keepFocus}
    data-tauri-drag-region
    in:xfade={{ duration: 240, delay: 260 }}
    out:xfade={{ duration: 160 }}
  >
    <div class="controls"><WindowControls /></div>
    {#key calm ? current : null}
      <div
        class="hole"
        aria-hidden="true"
        style:left="{placement.hole.left}px"
        style:top="{placement.hole.top}px"
        style:width="{placement.hole.width}px"
        style:height="{placement.hole.height}px"
        in:xfade={{ duration: 220 }}
      ></div>
      <div class="card" bind:this={cardEl} style:left="{placement.left}px" style:top="{placement.top}px" in:xfade={{ duration: 220 }}>
        {#key current}
          <div class="body" in:xfade={{ duration: 200 }}>
            <h2 id="tip-title">{t(tip.title)}</h2>
            <p id="tip-text">{t(tip.text)}</p>
          </div>
        {/key}
        <footer>
          <span class="count">{t('{n} из {total}', { n: position.n, total: position.total })}</span>
          <div class="buttons">
            <button class="ghost" bind:this={skipBtn} onclick={() => onboarding.finish(true)}>{t('Пропустить')}</button>
            <button class="primary" bind:this={nextBtn} onclick={advance}>{position.last ? t('Готово') : t('Дальше')}</button>
          </div>
        </footer>
      </div>
    {/key}
  </div>
{/if}

{#if offered}
  <div class="offer" role="region" aria-label={t('Показать, что где?')} in:pop={{ y: 12, delay: 500 }} out:pop={{ y: 8 }}>
    <h2>{t('Показать, что где?')}</h2>
    <div class="buttons">
      <button class="ghost" onclick={() => onboarding.declineOffer()}>{t('Не надо')}</button>
      <button class="primary" onclick={() => onboarding.acceptOffer()}>{t('Показать')}</button>
    </div>
  </div>
{/if}

<style>
  /* выше окна (.stage, 31) и настроек, ниже потока шагов 1–2 (900): пока он открыт, подсказки ждут */
  .tips {
    position: fixed;
    inset: 0;
    z-index: 800;
    overflow: hidden;
    outline: none;
    /* свой слой композитинга: анимированный canvas Главной (внутри .stage с perspective) не рисуется поверх затемнения */
    isolation: isolate;
    transform: translateZ(0);
  }
  /* кнопки окна над затемнением: окно можно свернуть и закрыть во время подсказок (как в потоке шагов 1–2) */
  .controls {
    position: absolute;
    top: var(--sp-2);
    right: var(--sp-2);
    z-index: 2;
  }
  /* затемнение — тень вокруг выреза: вырез и затемнение едут одним движением */
  .hole {
    position: absolute;
    box-sizing: border-box;
    border-radius: var(--radius-m);
    box-shadow: 0 0 0 100vmax rgba(0, 0, 0, 0.62);
    outline: 1px solid color-mix(in srgb, var(--accent) 70%, transparent);
    pointer-events: none;
  }
  .card {
    position: absolute;
    box-sizing: border-box;
    width: min(320px, calc(100vw - 24px));
    padding: var(--sp-4);
    border-radius: var(--radius-l);
    background: color-mix(in srgb, var(--surface-2) 96%, transparent);
    border: 1px solid var(--border-strong);
    /* карточка над затемнением — единственное, что поднято */
    box-shadow: 0 24px 60px rgba(0, 0, 0, 0.55);
  }
  .hole,
  .card {
    transition:
      left 0.42s var(--ease),
      top 0.42s var(--ease),
      width 0.42s var(--ease),
      height 0.42s var(--ease);
  }
  .calm .hole,
  .calm .card {
    transition: none;
  }
  .body {
    min-height: 0;
  }
  h2 {
    margin: 0;
    font-size: var(--fs-1);
    font-weight: 700;
    line-height: 1.3;
    color: var(--text);
  }
  p {
    margin: var(--sp-2) 0 0;
    font-size: var(--fs-2);
    line-height: 1.45;
    color: var(--text-2);
  }
  footer {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: var(--sp-3);
    margin-top: var(--sp-4);
  }
  .count {
    font-size: var(--fs-meta);
    color: var(--text-3);
    font-variant-numeric: tabular-nums;
  }
  .buttons {
    display: flex;
    gap: var(--sp-2);
  }
  .primary,
  .ghost {
    height: var(--ctl-s);
    padding: 0 var(--sp-4);
    border-radius: var(--radius-m);
    font-weight: 700;
    transition:
      background var(--fast) var(--ease),
      transform var(--fast) var(--ease);
  }
  .primary {
    background: var(--text);
    color: var(--bg, #000);
  }
  .ghost {
    background: var(--surface-3);
    color: var(--text-2);
    font-weight: 600;
  }
  .ghost:hover {
    background: var(--hover);
    color: var(--text);
  }
  .primary:active,
  .ghost:active {
    transform: scale(0.98);
  }
  .primary:focus-visible,
  .ghost:focus-visible {
    outline: 2px solid var(--accent);
    outline-offset: 2px;
  }
  /* предложение старому аккаунту: у правого нижнего угла, над плеером (его высоту выставляет App в --mini-h) */
  .offer {
    position: fixed;
    right: var(--sp-5);
    bottom: calc(var(--mini-h, 0px) + var(--sp-5) + var(--gap, 8px));
    z-index: 800;
    display: flex;
    align-items: center;
    gap: var(--sp-4);
    padding: var(--sp-3) var(--sp-3) var(--sp-3) var(--sp-4);
    border-radius: var(--radius-l);
    background: color-mix(in srgb, var(--surface-2) 96%, transparent);
    border: 1px solid var(--border-strong);
    box-shadow: 0 16px 40px rgba(0, 0, 0, 0.45);
  }
</style>
