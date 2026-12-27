<script lang="ts">
  // Шапка плейлиста / Любимых / альбома / исполнителя (pc/Screenshot_28, 19): крупная обложка
  // слева, справа название и подписи; ниже — Слушать · перемешать · В очередь и свои кнопки.
  import Icon from './Icon.svelte'
  import ListenButton from './ListenButton.svelte'
  import type { IconName } from './icons'
  import type { Snippet } from 'svelte'
  import { t } from '../lib/i18n.svelte'
  import { offline } from '../lib/offline.svelte'

  interface Props {
    title: string
    /** Значок перед названием (искры у умного плейлиста). */
    titleIcon?: IconName
    subtitle?: Snippet
    meta?: string
    image?: string | null
    covers?: string[]
    icon?: IconName
    round?: boolean
    disabled?: boolean
    disabledReason?: string
    /** Контекст очереди этой подборки: играет она — «Слушать» становится «Пауза» (ListenButton). */
    context?: string | null
    onplay: () => void
    onshuffle: () => void
    onqueue: () => void
    /** Кнопки после «В очередь» (лайк альбома, перенос в Sonar…). */
    actions?: Snippet
    /** Правая часть строки кнопок (правка, сортировка, поиск). */
    tools?: Snippet
    /** Режим выбора треков: пока есть, вместо всей строки кнопок — панель выбора (SelectBar). */
    selection?: Snippet
  }

  let { title, titleIcon, subtitle, meta, image = null, covers = [], icon = 'music', round = false, disabled = false, disabledReason, context = null, onplay, onshuffle, onqueue, actions, tools, selection }: Props = $props()
  let failed = $state(false)
</script>

<header class="head">
  <div class="cover" class:round class:heart={icon === 'heart'}>
    {#if image && !failed}
      <img src={offline.src(image)} alt="" draggable="false" onerror={() => (failed = true)} />
    {:else if covers.length >= 4}
      <span class="collage">{#each covers.slice(0, 4) as c, i (i)}<img src={offline.src(c)} alt="" draggable="false" />{/each}</span>
    {:else if covers.length}
      <img src={offline.src(covers[0])} alt="" draggable="false" />
    {:else}
      <Icon name={icon} size={56} filled={icon === 'heart'} stroke={1.5} />
    {/if}
  </div>
  <div class="text">
    <h1 class="selectable" {title}>{#if titleIcon}<span class="mark" aria-hidden="true"><Icon name={titleIcon} size={30} /></span>{/if}{title}</h1>
    {#if subtitle}<p class="sub">{@render subtitle()}</p>{/if}
    {#if meta}<p class="meta">{meta}</p>{/if}
  </div>
</header>

<div class="bar">
  {#if selection}
    {@render selection()}
  {:else}
    <ListenButton {context} {disabled} {disabledReason} {onplay} />
    <button class="round-btn" aria-label={t('Перемешать')} title={t('Перемешать')} {disabled} onclick={onshuffle}><Icon name="shuffle" size={17} /></button>
    <button class="pill" {disabled} onclick={onqueue}><Icon name="queue" size={16} /> {t('В очередь')}</button>
    {#if actions}{@render actions()}{/if}
    <span class="spacer"></span>
    {#if tools}{@render tools()}{/if}
  {/if}
</div>

<style>
  .head {
    display: flex;
    align-items: center;
    gap: 26px;
    padding: 8px 0 22px;
  }
  .cover {
    display: grid;
    place-items: center;
    flex-shrink: 0;
    width: 168px;
    height: 168px;
    overflow: hidden;
    border-radius: var(--radius-l);
    background: var(--plate);
    border: 1px solid var(--card-line);
    color: var(--text-2);
    box-shadow: 0 18px 40px rgba(0, 0, 0, 0.35);
  }
  .cover.round {
    border-radius: 50%;
  }
  /* сердце Любимых — в цвет темы */
  .cover.heart {
    color: var(--accent);
  }
  img {
    width: 100%;
    height: 100%;
    object-fit: cover;
  }
  .collage {
    display: grid;
    grid-template-columns: 1fr 1fr;
    width: 100%;
    height: 100%;
  }
  .text {
    min-width: 0;
  }
  h1 {
    font-size: calc(44px * var(--fs, 1));
    font-weight: 800;
    line-height: 1.1;
    /* overflow: hidden режет хвосты g, y, р при плотной строке — запас снизу под хвосты */
    padding-bottom: 0.12em;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .mark {
    display: inline-flex;
    vertical-align: -0.08em;
    margin-right: 10px;
    color: var(--accent);
  }
  .sub {
    margin: 8px 0 0;
    color: var(--text-2);
  }
  .meta {
    margin: 4px 0 0;
    font-size: calc(12px * var(--fs, 1));
    color: var(--text-3);
  }
  .bar {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 8px;
    margin-bottom: 12px;
  }
  .spacer {
    flex: 1;
  }
  .pill,
  .round-btn {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    gap: 8px;
    flex: none;
    height: 34px;
    border-radius: 999px;
    font-weight: 600;
    /* текст кнопки — всегда одной строкой: не влезает ряд — кнопка уходит на следующую строку целиком */
    white-space: nowrap;
    transition:
      transform var(--fast) var(--ease),
      background var(--fast) var(--ease);
  }
  .pill {
    padding: 0 16px;
    border: 1px solid var(--border-strong);
    color: var(--text);
  }
  .round-btn {
    width: 34px;
    border: 1px solid var(--border-strong);
    color: var(--text-2);
  }
  .pill:hover:not(:disabled),
  .round-btn:hover:not(:disabled) {
    background: var(--hover);
    color: var(--text);
  }
  button:active:not(:disabled) {
    transform: scale(0.95);
  }
  button:disabled {
    opacity: 0.4;
    cursor: default;
  }
  /* кнопки страницы (перенос, импорт…) — как «В очередь»: одна высота, одни поля, текст в одну строку */
  .bar :global(.tool) {
    display: inline-flex;
    flex: none;
    align-items: center;
    justify-content: center;
    gap: 8px;
    min-width: 34px;
    height: 34px;
    padding: 0 16px;
    border-radius: 999px;
    border: 1px solid var(--border-strong);
    color: var(--text);
    font-weight: 600;
    white-space: nowrap;
    transition: background var(--fast) var(--ease);
  }
  /* значки справа (переименовать, скрыть, сортировка…) — без рамки и с узкими полями, как раньше */
  .bar :global(.tool.plain) {
    padding: 0 8px;
    color: var(--text-2);
  }
  .bar :global(.tool:hover) {
    background: var(--hover);
    color: var(--text);
  }
  .bar :global(.tool.on) {
    color: var(--text);
  }
  .bar :global(.tool.plain) {
    border-color: transparent;
  }
</style>
