<script lang="ts">
  import './clip-entry.css'
  import Icon from './Icon.svelte'
  import { untrack } from 'svelte'
  // Кадр клипа в полноэкранном плеере (docs/WINDOWS_CLIP_LYRICS_UI.md): видимый плеер YouTube со своим звуком, поиск,
  // выбор и честная причина, если клипа нет. Размер задаёт родитель (player/clip-layout.ts), кадр заполняет его.
  // Ничего Sonar не лежит поверх iframe: подписи, источник и меню видео — под кадром и на кнопке видео; когда открыто
  // меню, видео на паузе и спрятано. Удалённой странице — песочница без доступа к Tauri, сообщения — только от нашего
  // iframe и только с youtube-nocookie. Команды плееру (играть, пауза, перемотка, громкость) шлёт `clips.video`.
  import { clips } from '../lib/clips/session.svelte'
  import type { ClipNone, ClipOption } from '../lib/clips/controller'
  import { commandMessage, embedUrl, listeningMessage, parseYtMessage, YT_ORIGIN, YT_PLAYING, type ClipFailure } from '../lib/clips/yt-embed'
  import { watchUrl } from '../lib/clips/manual-url'
  import { t } from '../lib/i18n.svelte'
  import { windowsClipText } from '../lib/clips/windows-copy'
  import { api } from '../lib/api'
  import { offline } from '../lib/offline.svelte'
  import { player } from '../player/player.svelte'
  import ManualClipLink from './ManualClipLink.svelte'

  let { covered = false }: { covered?: boolean } = $props()
  const view = $derived(clips.view)
  const ctl = clips.ctl
  const uid = $props.id()
  const BRIDGE = 1
  const READY_TIMEOUT_MS = 15_000
  let frame = $state<HTMLIFrameElement>()
  let ready = $state(false)
  let entryMode = $state<'search' | 'link'>('search')
  let failedLink = $state(false)
  let selectedId = $state<string>()
  let query = $state('')
  let searchOpenError = $state(false)
  let queriedRef = ''
  $effect(() => {
    const ref = 'ref' in view ? view.ref : ''
    if (queriedRef === ref) return
    queriedRef = ref
    query = [player.current?.artist, player.current?.title].filter(Boolean).join(' ').slice(0,200)
    entryMode = 'search'
    failedLink = false
    selectedId = undefined
    searchOpenError = false
  })

  const video = $derived(view.kind === 'video' ? view : null)
  // Кадр живёт всю попытку, независимо от фазы и раскладки. Повтор после ошибки монтирует новый кадр.
  const playKey = $derived(video ? `${video.ref}|${video.video.id}` : null)
  const attempt = $derived(video?.instance)
  const src = $derived(video ? embedUrl(video.video.id, location.origin, video.video.startSec) : undefined)

  function noneText(reason: ClipNone): string {
    switch (reason) {
      case 'offline': return t('Нет сети')
      case 'unconfigured': return t('Поиск клипов не настроен')
      case 'quota': return t('Поиск клипов на сегодня исчерпан')
      case 'limit': return t('Слишком много поисков клипов, попробуй позже')
      case 'unavailable': return t('YouTube сейчас не отвечает')
      case 'signed_out': return t('Войди в Sonar, чтобы искать клипы')
      case 'not_found': return t('Клип не найден')
      case 'weak': return t('Точного совпадения нет — клип не включён')
      default: return t('Не удалось найти клип')
    }
  }
  function failureText(f: ClipFailure): string {
    switch (f) {
      case 'bad_request': return t('YouTube не принял ссылку на это видео')
      case 'unavailable': return t('Видео удалено или скрыто')
      case 'not_embeddable': return t('Автор запретил показывать это видео в приложениях')
      case 'identity': return t('YouTube не пустил встроенный плеер в этом приложении')
      case 'timeout': return t('Плеер YouTube не ответил')
      default: return t('Встроенный плеер YouTube не смог показать видео')
    }
  }
  const options = $derived(view.kind === 'choose' || view.kind === 'none' ? view.options : [])
  const selected = $derived(options.find(o => o.id === selectedId))
  const searching = $derived(view.kind === 'searching')
  const externalFallback = $derived(view.kind === 'none' || (view.kind === 'choose' && !options.length))
  const canSearch = $derived(!searching && !offline.on && !!query.trim() &&
    !(view.kind === 'none' && (view.reason === 'quota' || view.reason === 'signed_out')))
  function find(ref: string) {
    if (!canSearch) return
    selectedId = undefined
    searchOpenError = false
    ctl.searchFor(ref, query)
  }
  function pick() {
    if (selected && !offline.on) ctl.pick(selected.id)
  }
  const duration = (sec?: number) => sec ? `${Math.floor(sec / 60)}:${String(Math.round(sec % 60)).padStart(2, '0')}` : ''
  async function openSearch(ref: string) {
    const term = query.trim()
    if (clips.remotelyDisabled || offline.on || !term || ref !== player.current?.ref) return
    searchOpenError = false
    try { await api.openUrl('https://www.youtube.com/results?search_query=' + encodeURIComponent(term)) }
    catch { if (queriedRef === ref && query.trim() === term) searchOpenError = true }
  }
  function external(id: string) { const url = watchUrl(id); if (url && !clips.remotelyDisabled && !offline.on) void api.openUrl(url).catch(() => undefined) }

  // мост IFrame API по postMessage: только наш iframe и только с источника youtube-nocookie;
  // события прошлого ролика не доходят — у каждого ролика свой обработчик и свой ключ в `clips.video`
  $effect(() => {
    const key = playKey, node = frame, instance = attempt
    const target = node?.contentWindow
    if (!key || !target) return
    const cut = key.lastIndexOf('|')
    const ref = key.slice(0, cut), id = key.slice(cut + 1)
    const tv = clips.video
    ready = false
    // Прослушиваем и останавливаем именно этот iframe, даже если bind:this уже указывает на следующий.
    const post = (message: string) => target.postMessage(message, YT_ORIGIN)
    clips.connect((func, args) => post(commandMessage(BRIDGE, func, args)))
    const onMessage = (e: MessageEvent) => {
      if (e.source !== target || e.origin !== YT_ORIGIN || clips.remotelyDisabled) return
      for (const ev of parseYtMessage(e.data)) {
        if (ctl.view.kind !== 'video' || ctl.view.instance !== instance) break
        if (ev.type === 'ready') {
          if (ready) continue
          ready = true
          clearInterval(knock)
          clearTimeout(giveUp)
          post(commandMessage(BRIDGE, 'addEventListener', ['onStateChange']))
          post(commandMessage(BRIDGE, 'addEventListener', ['onError']))
          post(commandMessage(BRIDGE, 'addEventListener', ['onAutoplayBlocked']))
          tv.onReady(key)
          ctl.videoReady(ref, id)
        } else if (ev.type === 'blocked') { if (!tv.playing) ctl.videoBlocked(ref, id) }
        else if (ev.type === 'state') {
          if (ev.state === YT_PLAYING && (covered || document.visibilityState !== 'visible' || player.current?.ref !== ref)) {
            post(commandMessage(BRIDGE, 'pauseVideo'))
            continue
          }
          tv.onState(key, ev.state)
          ctl.videoState(ref, id, ev.state)
          if (ev.state === YT_PLAYING && !ctl.driving) post(commandMessage(BRIDGE, 'pauseVideo'))
        } else if (ev.type === 'error') ctl.videoError(ref, id, ev.code)
        else if (ev.type === 'buffered') tv.onBuffered(key, ev.fraction)
        else if (ev.type === 'duration') tv.onDuration(key, ev.sec)
        else if (tv.onTime(key, ev.sec)) ctl.videoTime(ref, id, ev.sec)
      }
    }
    window.addEventListener('message', onMessage)
    const knock = setInterval(() => { if (!ready) post(listeningMessage(BRIDGE)) }, 250)
    const giveUp = setTimeout(() => { if (!ready) ctl.videoError(ref, id, 'timeout') }, READY_TIMEOUT_MS)
    return () => {
      window.removeEventListener('message', onMessage)
      clearInterval(knock)
      clearTimeout(giveUp)
      post(commandMessage(BRIDGE, 'stopVideo'))
      clips.connect(null)
    }
  })
  // одна дорожка за раз: видео играет, только когда оно источник, его ничто не закрывает и пользователь не на паузе
  $effect(() => { const hidden = covered; untrack(() => { clips.video.setCovered(hidden); if (hidden) ctl.cancelStarting(); else ctl.frameUncovered() }) })
  // громкость Sonar — и для видео (та же кривая, что у музыки)
  $effect(() => {
    const v = player.volume
    if (ready) untrack(() => clips.video.setVolume(v))
  })
</script>

{#snippet option(o: ClipOption)}
  <li><button type="button" class="option" aria-pressed={selectedId === o.id} onclick={() => selectedId = o.id}
    onkeydown={e => { if (e.key === 'Enter' && selected?.id === o.id) { e.preventDefault(); pick() } }}>
    {#if !offline.on}<img alt="" width="64" height="36" loading="lazy"
      src={offline.src('https://i.ytimg.com/vi/' + o.id + '/mqdefault.jpg')} referrerpolicy="no-referrer"
      onerror={e => e.currentTarget.setAttribute('hidden', '')} />{/if}
    <b>{o.title}</b>
    <small>{[o.official && windowsClipText('Официальный клип'), o.channel, o.durationSec && duration(o.durationSec)].filter(Boolean).join(' · ')}</small>
  </button></li>
{/snippet}

{#snippet search(ref: string)}
  <form class="clip-entry-form" aria-busy={searching} onsubmit={e => { e.preventDefault(); if (selected) pick(); else find(ref) }}>
    <label for="{uid}-search" class="clip-entry-label">{windowsClipText('Артист и название трека')}</label>
    <div class="clip-entry-fields">
      <input id="{uid}-search" class="clip-entry-input" type="search" bind:value={query} maxlength="200" autocomplete="off"
        oninput={() => { selectedId = undefined; searchOpenError = false }} />
      <button class="clip-entry-button primary" type={selected ? 'button' : 'submit'} disabled={!canSearch}
        onclick={() => { if (selected) find(ref) }}>{t('Поиск')}</button>
    </div>
    {#if options.length}
      <span class="source-label" id="{uid}-results">{windowsClipText('Результаты YouTube')}</span>
      <ul aria-labelledby="{uid}-results">{#each options as o (o.id)}{@render option(o)}{/each}</ul>
      <button class="clip-entry-button primary choose" type="submit" disabled={!selected || offline.on}>{windowsClipText('Включить в плеере')}</button>
    {/if}
  </form>
  {#if searchOpenError}<small class="clip-entry-feedback" role="status">{t('Не удалось открыть ссылку')}</small>{/if}
{/snippet}

{#snippet back()}
  <button class="clip-entry-button quiet" type="button" onclick={() => ctl.skip()}>{t('Вернуться к треку')}</button>
{/snippet}

{#snippet modes(link: boolean, activate: (link: boolean) => void)}
  <div class="entry-modes" role="group" aria-label={t('Клип')}>
    <button type="button" aria-pressed={!link} onclick={() => activate(false)}><Icon name="search" size={16} />{windowsClipText('Поиск клипа')}</button>
    <button type="button" aria-pressed={link} onclick={() => activate(true)}><Icon name="link" size={16} />{windowsClipText('Прямая ссылка')}</button>
  </div>
{/snippet}

<div class="stage" role="region" aria-label={t('Клип')}>
  {#if view.kind === 'video' && src}
    <div class="screen" class:hidden={covered}>
      {#key video?.instance}
        <iframe bind:this={frame} {src} title={t('Клип на YouTube')}
          sandbox="allow-scripts allow-same-origin allow-presentation"
          allow="autoplay; encrypted-media; picture-in-picture; fullscreen" allowfullscreen
          referrerpolicy="strict-origin-when-cross-origin"></iframe>
      {/key}
      {#if covered}<p class="cover-note">{t('Видео на паузе, пока открыто меню')}</p>{/if}
    </div>
  {:else if view.kind === 'confirm'}
    <div class="screen note">
      <p role="status">{t('Сейчас играет сведение. Клип YouTube звучит сам — сведение для этого трека остановится.')}</p>
      <div class="actions">
        <button type="button" class="main" onclick={() => ctl.confirm()}>{t('Смотреть клип вместо сведения')}</button>
        <button type="button" onclick={() => ctl.skip()}>{t('Остаться со сведением')}</button>
      </div>
    </div>
  {:else if view.kind === 'searching' || view.kind === 'choose' || view.kind === 'none'}
    <div class="entry-scroll">
      <div class="entry-panel">
        {@render modes(entryMode === 'link', (link) => entryMode = link ? 'link' : 'search')}
        {#if entryMode === 'search'}
          <p class="entry-status" role="status">{view.kind === 'searching' ? t('Ищу клип…') : view.kind === 'none' ? noneText(view.reason)
            : view.close ? t('Два похожих клипа — выбери нужный') : options.length ? t('Выбери клип') : t('Других клипов не нашлось')}</p>
          {@render search(view.ref)}
        {:else}
          <ManualClipLink trackRef={view.ref} />
        {/if}
        <div class="entry-actions">
          {#if entryMode === 'search' && externalFallback}
            <button class="clip-entry-button quiet" type="button" disabled={offline.on || !query.trim()}
              onclick={() => { if ('ref' in view) void openSearch(view.ref) }}>{t('Открыть поиск на YouTube')}</button>
          {/if}
          {@render back()}
        </div>
      </div>
    </div>
  {:else if view.kind === 'failed'}
    <div class="entry-scroll">
      <div class="entry-panel">
        {@render modes(failedLink, (link) => failedLink = link)}
        <p class="entry-status" role="status">{failureText(view.failure)}</p>
        {#if failedLink}<ManualClipLink trackRef={view.ref} />
        {:else}
          <div class="entry-actions">
            <button type="button" class="clip-entry-button primary" onclick={() => ctl.chooseOther()}>{t('Выбрать другой')}</button>
            <button type="button" class="clip-entry-button" onclick={() => ctl.reject()}>{t('Это не тот клип')}</button>
          </div>
        {/if}
        <div class="entry-actions">
          <button class="clip-entry-button quiet" type="button" disabled={offline.on} onclick={() => { if (view.kind === 'failed') external(view.video.id) }}>{t('Открыть на YouTube')}</button>
          {@render back()}
        </div>
      </div>
    </div>
  {/if}
</div>

<style>
  .stage { width: 100%; height: 100%; min-width: 0; }
  .screen {
    position: relative; width: 100%; height: 100%; border-radius: 14px; overflow: hidden;
    background: #000; box-shadow: 0 24px 60px -20px rgba(0, 0, 0, 0.8);
  }
  /* видео не обрезается и не растягивается: плеер YouTube сам вписывает кадр в 16:9 */
  iframe { display: block; width: 100%; height: 100%; border: 0; }
  .screen.hidden iframe { visibility: hidden; }
  .cover-note { position: absolute; inset: 0; display: grid; place-items: center; margin: 0; padding: var(--sp-4);
    color: rgba(255, 255, 255, 0.7); text-align: center; }
  .note { display: grid; align-content: center; justify-items: center; gap: var(--sp-3); padding: var(--sp-5);
    background: rgba(255, 255, 255, 0.06); text-align: center; box-sizing: border-box; }
  .note p { margin: 0; font-weight: 650; }
  .entry-scroll {
    display: flex; width: 100%; height: 100%; box-sizing: border-box;
    overflow: auto; overscroll-behavior: contain; scrollbar-width: none; padding: var(--sp-2);
  }
  .entry-panel {
    display: grid; gap: var(--sp-3); width: min(100%, 550px); margin: auto;
    box-sizing: border-box; padding: clamp(12px, 3vw, 24px);
    border-radius: var(--radius-l); border: 1px solid rgba(255,255,255,.13);
    color: #fff; background: #171719;
    --clip-entry-primary: #fff; --clip-entry-ink: #171719;
  }
  .entry-status { margin: 0; font-size: var(--fs-1); font-weight: 650; overflow-wrap: anywhere; }
  .entry-actions { display: flex; flex-wrap: wrap; gap: var(--sp-1); }
  .entry-actions :last-child { margin-inline-start: auto; }
  ul { display: grid; gap: 4px; margin: 0; padding: 0; list-style: none; }
  .option { display: grid; width: 100%; gap: 2px; padding: 8px 10px; border-radius: var(--radius-s); text-align: left;
    background: rgba(255, 255, 255, 0.06); color: #fff; }
  .option:hover, .option:focus-visible, .option[aria-pressed='true'] { background: rgba(255, 255, 255, 0.14); }
  .option[aria-pressed='true'] { outline: 1px solid currentColor; outline-offset: -1px; }
  .option:has(img:not([hidden])) { grid-template-columns: 64px minmax(0, 1fr); column-gap: 10px; align-items: center; }
  .option img { grid-row: span 2; border-radius: 4px; object-fit: cover; }
  .option b { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .option small { overflow-wrap: anywhere; color: rgba(255, 255, 255, 0.65); }
  .actions { display: flex; flex-wrap: wrap; justify-content: center; gap: var(--sp-2); }
  .actions button { height: var(--ctl-s); padding: 0 var(--sp-4); border-radius: 999px; font-weight: 600; color: #fff;
    background: rgba(255, 255, 255, 0.1); }
  .actions button:hover:not(:disabled) { background: rgba(255, 255, 255, 0.18); }
  .actions button.main { background: #fff; color: #000; }
  .actions button:disabled { opacity: 0.45; cursor: default; }
  .source-label { font-size: var(--fs-2); color: rgba(255,255,255,.72); font-weight: 650; }
  .choose { justify-self: start; }
  .entry-modes {
    display: flex; flex-wrap: wrap; gap: 4px; padding: 4px;
    background: rgba(255,255,255,.065); border-radius: var(--radius-m);
  }
  .entry-modes button {
    display: inline-flex; flex: 1 1 9rem; align-items: center; justify-content: center; gap: var(--sp-2);
    min-height: var(--ctl-s); padding: 4px var(--sp-2); border-radius: var(--radius-s);
    color: rgba(255,255,255,.76); font-weight: 650; text-align: center;
  }
  .entry-modes button:hover:not([aria-pressed='true']) { background: rgba(255,255,255,.06); color: #fff; }
  .entry-modes button[aria-pressed='true'] { background: rgba(255,255,255,.16); color: #fff; }
  .entry-modes button:focus-visible { outline: 2px solid #fff; outline-offset: -2px; }

</style>
